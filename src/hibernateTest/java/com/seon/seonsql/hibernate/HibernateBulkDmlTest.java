package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.SecondaryTable;
import jakarta.persistence.Version;
import org.hibernate.SessionFactory;
import org.hibernate.StaleStateException;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** HQL and mappings that Hibernate turns into INSERT .. SELECT, MERGE and conditions on _rowid_. */
@Timeout(120)
class HibernateBulkDmlTest {
    @Entity(name = "Dept")
    static class Dept {
        @Id
        Long id;
        String name;
    }

    @Entity(name = "Emp")
    static class Emp {
        @Id
        Long id;
        String name;
        Integer age;
        @ManyToOne(fetch = FetchType.LAZY)
        Dept dept;
    }

    @Entity(name = "Item")
    static class Item {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        String name;
        @Version
        int version;
    }

    @Entity(name = "Plain")
    static class Plain {
        @Id
        Long id;
        String name;
        @Version
        int version;
    }

    @Entity(name = "Owner")
    @SecondaryTable(name = "OwnerX")
    static class Owner {
        @Id
        Long id;
        String name;
        @Column(table = "OwnerX")
        String more;
    }

    @Entity(name = "Note")
    static class Note {
        @Id
        @GeneratedValue(strategy = GenerationType.SEQUENCE)
        Long id;
        String name;
    }

    @Entity(name = "Doc")
    @Inheritance(strategy = InheritanceType.JOINED)
    static class Doc {
        @Id
        @GeneratedValue(strategy = GenerationType.SEQUENCE)
        Long id;
        String name;
    }

    @Entity(name = "Memo")
    static class Memo extends Doc {
        Integer pages;
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        Configuration cfg = new Configuration();
        for (Class<?> entity : List.of(Dept.class, Emp.class, Item.class, Plain.class, Owner.class, Note.class,
                Doc.class, Memo.class)) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", "create");
        factory = cfg.buildSessionFactory();
        factory.inTransaction(s -> {
            for (long id = 1; id <= 2; id++) {
                Dept dept = new Dept();
                dept.id = id;
                dept.name = "dept" + id;
                s.persist(dept);
            }
            for (long id = 1; id <= 4; id++) {
                Emp emp = new Emp();
                emp.id = id;
                emp.name = "emp" + id;
                emp.age = 30;
                emp.dept = id == 4 ? null : s.getReference(Dept.class, id < 3 ? 1L : 2L);
                s.persist(emp);
            }
        });
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    private int execute(String hql) {
        return factory.fromTransaction(s -> s.createMutationQuery(hql).executeUpdate());
    }

    private String rows(String hql) {
        return factory.fromTransaction(s -> s.createQuery(hql, Object[].class).list()).stream()
                .map(row -> Arrays.stream(row).map(String::valueOf).collect(Collectors.joining(",")))
                .collect(Collectors.joining(" "));
    }

    @Test
    @DisplayName("HQL insert select로 다른 엔티티와 같은 엔티티에 넣는다")
    void insertsFromAQuery() {
        assertEquals(4, execute("insert into Item (name) select e.name from Emp e order by e.id"));
        assertEquals("1,emp1,0 2,emp2,0 3,emp3,0 4,emp4,0", rows("select i.id, i.name, i.version from Item i order by i.id"));

        assertEquals(2, execute("insert into Emp (id, name, age, dept) select e.id + 10, e.name, 7, e.dept from Emp e where e.dept.name = 'dept1'"));
        assertEquals("11,emp1,7,1 12,emp2,7,1", rows("select e.id, e.name, e.age, e.dept.id from Emp e where e.id > 10 order by e.id"));
    }

    /** More rows than one step of the sequence, which is 50. */
    private void persistEmps() {
        factory.inTransaction(s -> {
            for (long id = 101; id <= 220; id++) {
                Emp emp = new Emp();
                emp.id = id;
                emp.name = "many";
                emp.age = (int) id;
                s.persist(emp);
            }
        });
    }

    @Test
    @DisplayName("HQL insert select가 SEQUENCE id를 겹치지 않게 만들고, 그 뒤의 persist와도 겹치지 않는다")
    void insertSelectWithSequence() {
        // given
        persistEmps();
        factory.inTransaction(s -> s.persist(new Note()));

        // when, then
        assertEquals(120, execute("insert into Note (name) select e.name from Emp e where e.age > 100"));
        assertEquals(0, execute("insert into Note (name) select e.name from Emp e where e.age > 1000"));
        assertEquals(2, execute("insert into Note (name) select e.name from Emp e where e.id < 3"));
        factory.inTransaction(s -> {
            for (int i = 0; i < 60; i++) {
                s.persist(new Note());
            }
        });
        assertEquals("183,183,120", rows("select count(*), count(distinct n.id), sum(case when n.name = 'many' then 1 else 0 end) from Note n"));
    }

    @Test
    @DisplayName("JOINED 상속에 HQL insert select를 하면 부모와 자식 테이블에 같은 id의 행이 생긴다")
    void insertSelectIntoJoined() {
        // given
        persistEmps();
        factory.inTransaction(s -> s.persist(new Memo()));

        // when, then
        assertEquals(120, execute("insert into Memo (name, pages) select e.name, e.age from Emp e where e.age > 100"));
        assertEquals(0, execute("insert into Memo (name, pages) select e.name, e.age from Emp e where e.age > 1000"));
        assertEquals(2, execute("insert into Memo (name, pages) select concat(e.name, '!'), e.id from Emp e where e.id < 3"));
        assertEquals(1, execute("insert into Doc (name) select e.name from Emp e where e.id = 1"));
        factory.inTransaction(s -> {
            for (int i = 0; i < 60; i++) {
                s.persist(new Memo());
            }
        });
        assertEquals("184,184", rows("select count(*), count(distinct d.id) from Doc d"));
        assertEquals("120,19260", rows("select count(*), sum(m.pages) from Memo m where m.name = 'many'"));
        assertEquals("emp1!,1 emp2!,2", rows("select m.name, m.pages from Memo m where m.pages < 100 order by m.pages"));
        assertEquals("183,183,0", factory.fromTransaction(s -> s.createNativeQuery("select (select count(*) from Memo), "
                + "(select count(*) from Memo m join Doc d on d.id = m.id), (select count(*) from HTE_Memo)", Object[].class)
                .getResultList().stream().map(row -> Arrays.stream(row).map(String::valueOf).collect(Collectors.joining(","))).findFirst().orElseThrow()));
    }

    @ParameterizedTest
    @DisplayName("on conflict do update가 있는 행은 고치고 없는 행은 넣는다")
    @CsvSource(delimiter = '|', value = {
            "do update set name = excluded.name | 2 | 1,dup 9,new",
            "do update set name = excluded.name where age > 100 | 1 | 1,emp1 9,new",
    })
    void resolvesConflicts(String action, int count, String expected) {
        assertEquals(count, execute("insert into Emp (id, name, age) values (1, 'dup', 1), (9, 'new', 1) on conflict (id) " + action));

        assertEquals(expected, rows("select e.id, e.name from Emp e where e.id in (1, 9) order by e.id"));
    }

    @Test
    @DisplayName("on conflict do nothing은 0행이고 트랜잭션을 이어 갈 수 있다")
    void ignoresAConflict() {
        factory.inTransaction(s -> {
            assertEquals(0, s.createMutationQuery("insert into Emp (id, name) values (1, 'dup') on conflict do nothing").executeUpdate());
            assertEquals(1, s.createMutationQuery("insert into Emp (id, name) values (9, 'new') on conflict do nothing").executeUpdate());
        });

        assertEquals("1,emp1 9,new", rows("select e.id, e.name from Emp e where e.id in (1, 9) order by e.id"));
    }

    @Test
    @DisplayName("연관 엔티티 조건이 든 update와 delete가 맞는 행만 바꾼다")
    void filtersByAnAssociation() {
        assertEquals(2, execute("update Emp e set e.age = 0 where e.dept.name = 'dept1'"));
        assertEquals("1,0 2,0 3,30 4,30", rows("select e.id, e.age from Emp e order by e.id"));

        assertEquals(1, execute("delete from Emp e where e.dept.name = 'dept2'"));
        assertEquals(1, execute("delete from Emp e where e.dept.name = 'dept1' and e.id > 1"));
        assertEquals("1,0 4,30", rows("select e.id, e.age from Emp e order by e.id"));
    }

    @Test
    @DisplayName("StatelessSession.upsert가 버전 없는 엔티티를 넣고 고친다")
    void upsertsWithoutAVersion() {
        for (String name : List.of("first", "second")) {
            factory.inStatelessTransaction(s -> {
                Dept dept = new Dept();
                dept.id = 7L;
                dept.name = name;
                s.upsert(dept);
            });
            assertEquals("7," + name, rows("select d.id, d.name from Dept d where d.id = 7"));
        }
    }

    @Test
    @DisplayName("StatelessSession.upsert가 버전을 올리고 옛 버전이면 실패한다")
    void upsertsWithAVersion() {
        Plain plain = new Plain();
        plain.id = 1L;
        plain.name = "a";
        factory.inStatelessTransaction(s -> s.upsert(plain));
        plain.name = "b";
        factory.inStatelessTransaction(s -> s.upsert(plain));
        String current = rows("select p.name, p.version from Plain p");
        assertEquals("b", current.substring(0, 1));

        factory.inTransaction(s -> s.createMutationQuery("update Plain p set p.version = 50").executeUpdate());
        plain.name = "stale";
        assertThrows(StaleStateException.class, () -> factory.inStatelessTransaction(s -> s.upsert(plain)));
        assertEquals("b,50", rows("select p.name, p.version from Plain p"));
    }

    @Test
    @DisplayName("@SecondaryTable의 행을 넣고, 고치고, 값이 없으면 지운다")
    void keepsASecondaryTable() {
        factory.inTransaction(s -> {
            Owner owner = new Owner();
            owner.id = 1L;
            owner.name = "seon";
            s.persist(owner);
        });
        assertEquals(0, secondaryRows());

        factory.inTransaction(s -> s.find(Owner.class, 1L).more = "x");
        assertEquals("x", factory.fromTransaction(s -> s.find(Owner.class, 1L).more));
        factory.inTransaction(s -> s.find(Owner.class, 1L).more = "y");
        assertEquals("y", factory.fromTransaction(s -> s.find(Owner.class, 1L).more));
        assertEquals(1, secondaryRows());

        factory.inTransaction(s -> s.find(Owner.class, 1L).more = null);
        assertNull(factory.fromTransaction(s -> s.find(Owner.class, 1L).more));
        assertEquals(0, secondaryRows());
    }

    private long secondaryRows() {
        return factory.fromTransaction(s -> s.createNativeQuery("select count(*) from OwnerX", Long.class).getSingleResult());
    }
}
