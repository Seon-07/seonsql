package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Embedded;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinColumns;
import jakarta.persistence.LockModeType;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.Version;
import org.hibernate.ScrollableResults;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.Formula;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.NaturalId;
import org.hibernate.cfg.Configuration;
import org.hibernate.exception.DataException;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.hibernate.type.SqlTypes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The HQL and the mappings of ordinary applications. Expected values are the answers of H2 2.3.232, unless a comment says otherwise. */
@Timeout(120)
class HibernateSqlCoverageTest {
    enum Status {
        NEW,
        PAID,
        DONE
    }

    @Entity(name = "Dept")
    static class Dept {
        @Id
        Long id;
        String name;
        @OneToMany(mappedBy = "dept", cascade = CascadeType.ALL)
        List<Emp> emps = new ArrayList<>();
    }

    @Entity(name = "Emp")
    static class Emp {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        String name;
        @ManyToOne(fetch = FetchType.LAZY)
        Dept dept;
        @ManyToOne(fetch = FetchType.LAZY)
        Emp boss;
        @Column(precision = 12, scale = 2)
        BigDecimal sal;
        int age;
        Integer bonus;
        Double rate;
        boolean active;
        @Enumerated(EnumType.STRING)
        Status status;
        LocalDate hired;
        LocalDateTime seen;
        @Version
        int version;
    }

    @Entity(name = "Texts")
    static class Texts {
        @Id
        Long id;
        @Column(length = 100_000)
        String text;
        @JdbcTypeCode(SqlTypes.LONG32VARCHAR)
        String longer;
        @Column(length = 100_000)
        byte[] data;
    }

    @Entity(name = "Zoned")
    static class Zoned {
        @Id
        Long id;
        Instant instant;
        OffsetDateTime withOffset;
        ZonedDateTime withZone;
        Duration duration;
    }

    @Entity(name = "Basics")
    static class Basics {
        @Id
        Long id;
        byte b;
        short s;
        float f;
        char c;
        Character none;
        BigInteger big;
        UUID uuid;
        byte[] raw;
    }

    @Entity(name = "Arrays")
    static class ArrayEntity {
        @Id
        Long id;
        String[] tags;
        List<Integer> numbers;
    }

    @Embeddable
    static class Address {
        String city;
        String zip;
    }

    @Entity(name = "Member")
    static class Member {
        @Id
        Long id;
        @Embedded
        Address address;
        @ElementCollection
        Set<String> tags = new HashSet<>();
        @ElementCollection
        @OrderColumn
        List<String> steps = new ArrayList<>();
        @ElementCollection
        Map<String, Integer> scores = new HashMap<>();
        @ManyToMany
        Set<Member> friends = new HashSet<>();
    }

    @Entity(name = "Pay")
    @Inheritance(strategy = InheritanceType.SINGLE_TABLE)
    static class Pay {
        @Id
        Long id;
    }

    @Entity(name = "CardPay")
    static class CardPay extends Pay {
        String card;
    }

    @Entity(name = "Animal")
    @Inheritance(strategy = InheritanceType.JOINED)
    static class Animal {
        @Id
        Long id;
        String name;
    }

    @Entity(name = "Dog")
    static class Dog extends Animal {
        int bark;
    }

    @Entity(name = "Cat")
    static class Cat extends Animal {
        int lives;
    }

    @Embeddable
    record OrderKey(Long shop, Long no) {
    }

    @Entity(name = "Ord")
    static class Ord {
        @EmbeddedId
        OrderKey id;
        String memo;
        @OneToMany(mappedBy = "ord", cascade = CascadeType.ALL)
        List<OrdLine> lines = new ArrayList<>();
    }

    @Entity(name = "OrdLine")
    static class OrdLine {
        @Id
        Long id;
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumns({@JoinColumn(name = "ord_shop", referencedColumnName = "shop"), @JoinColumn(name = "ord_no", referencedColumnName = "no")})
        Ord ord;
        int qty;
    }

    @Entity(name = "FromSequence")
    static class FromSequence {
        @Id
        @GeneratedValue(strategy = GenerationType.SEQUENCE)
        Long id;
    }

    @Entity(name = "FromTable")
    static class FromTable {
        @Id
        @GeneratedValue(strategy = GenerationType.TABLE)
        Long id;
    }

    @Entity(name = "Product")
    static class Product {
        @Id
        Long id;
        int a;
        int b;
        @Formula("a + b")
        int total;
        @CreationTimestamp
        LocalDateTime made;
        @ColumnDefault("'x'")
        String kind;
        @NaturalId
        @Column(length = 10)
        String code;
    }

    private static String url;
    private static SessionFactory factory;

    @BeforeAll
    static void setUp() {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        factory = open(url, Dept.class, Emp.class, Texts.class, Zoned.class, Basics.class, Member.class, Pay.class, CardPay.class,
                Animal.class, Dog.class, Cat.class, Ord.class, OrdLine.class, FromSequence.class, FromTable.class, Product.class);
        factory.inTransaction(HibernateSqlCoverageTest::seed);
    }

    @AfterAll
    static void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    private static SessionFactory open(String url, Class<?>... entities) {
        Configuration cfg = new Configuration();
        for (Class<?> entity : entities) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", "create");
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        return cfg.buildSessionFactory();
    }

    private static void seed(Session s) {
        for (long id = 1; id <= 4; id++) {
            Dept dept = new Dept();
            dept.id = id;
            dept.name = "dept" + id;
            s.persist(dept);
        }
        List<String> names = List.of("kim", "lee", "Park", "choi", "kang", " yoon ", "han_a", "kim");
        Emp first = null;
        for (int i = 0; i < 8; i++) {
            Emp emp = new Emp();
            emp.name = names.get(i);
            emp.dept = i == 7 ? null : s.getReference(Dept.class, i % 3 + 1L);
            emp.boss = first;
            emp.sal = new BigDecimal(i * 1000 + 123 + ".55");
            emp.age = 20 + i * 3;
            emp.bonus = i % 3 == 0 ? null : i * 10;
            emp.rate = i * 1.37 - 2;
            emp.active = i % 2 == 0;
            emp.status = Status.values()[i % 3];
            emp.hired = LocalDate.of(2024, 1 + i, 5 + i);
            emp.seen = LocalDateTime.of(2024, 3, 1 + i, i, 30, 15);
            s.persist(emp);
            first = i == 0 ? emp : first;
        }
    }

    private static void rolledBack(Consumer<Session> work) {
        try (Session s = factory.openSession()) {
            Transaction tx = s.beginTransaction();
            try {
                work.accept(s);
            } finally {
                tx.rollback();
            }
        }
    }

    private static void store(Session s, Object... entities) {
        for (Object entity : entities) {
            s.persist(entity);
        }
        s.flush();
        s.clear();
    }

    /** @return the rows with ";" between them, sorted when the query leaves the order open */
    private static String rows(Session s, String hql) {
        Stream<String> rows = s.createSelectionQuery(hql, Object.class).getResultList().stream().map(HibernateSqlCoverageTest::show);
        return (hql.contains("order by") ? rows : rows.sorted()).collect(Collectors.joining(";"));
    }

    private static String show(Object value) {
        return switch (value) {
            case null -> "null";
            case Object[] row -> Arrays.stream(row).map(HibernateSqlCoverageTest::show).collect(Collectors.joining(","));
            case Emp emp -> "Emp" + emp.id;
            case Dept dept -> "Dept" + dept.id;
            case BigDecimal number -> number.stripTrailingZeros().toPlainString();
            case Double number -> show(BigDecimal.valueOf(number).setScale(6, RoundingMode.HALF_UP));
            default -> value.toString();
        };
    }

    @ParameterizedTest
    @CsvSource(delimiterString = "=>", quoteCharacter = '"', textBlock = """
            # conditions, joins, grouping
            select e from Emp e where e.dept.name = 'dept1' => Emp1;Emp4;Emp7
            select e from Emp e join fetch e.dept d where d.id > 1 order by e.id => Emp2;Emp3;Emp5;Emp6
            select distinct d from Dept d left join fetch d.emps order by d.id => Dept1;Dept2;Dept3;Dept4
            select e.status, count(e), avg(e.age) from Emp e group by e.status having count(e) > 1 order by e.status => DONE,2,30.5;NEW,3,29;PAID,3,32
            select e from Emp e where e.dept is null => Emp8
            select e from Emp e where e.dept.id in (1, 2) and e.name like 'k%' => Emp1;Emp5
            select e from Emp e where e.name like 'han\\_%' escape '\\' => Emp7
            select e from Emp e where e.bonus between 10 and 50 => Emp2;Emp3;Emp5;Emp6
            select d from Dept d where d.emps is empty => Dept4
            select d from Dept d where size(d.emps) > 2 => Dept1
            select e from Emp e where e member of e.dept.emps => Emp1;Emp2;Emp3;Emp4;Emp5;Emp6;Emp7
            select e from Emp e where e.sal > all (select x.sal from Emp x where x.age < 30) => Emp5;Emp6;Emp7;Emp8
            select e from Emp e where e.sal > any (select x.sal from Emp x where x.age > 30) => Emp6;Emp7;Emp8
            select e from Emp e where exists (select 1 from Emp x where x.boss = e) => Emp1
            select case when e.age > 30 then 'old' else 'young' end from Emp e order by e.id => young;young;young;young;old;old;old;old
            select case e.status when Status.NEW then 1 else 2 end from Emp e order by e.id => 1;2;2;1;2;2;1;2
            select new map(e.name as n, e.age as a) from Emp e where e.id = 1 => {a=20, n=kim}
            select e.name || '-' || e.age from Emp e order by e.id => kim-20;lee-23;Park-26;choi-29;kang-32; yoon -35;han_a-38;kim-41
            select e from Emp e order by e.bonus desc nulls last, e.id limit 3 offset 1 => Emp6;Emp5;Emp3
            select e.dept.name, sum(e.sal) from Emp e group by e.dept.name order by 2 desc => dept1,9370.65;dept3,7247.1;dept2,5247.1
            select count(distinct e.dept) from Emp e => 3
            select e.id, d.id from Emp e cross join Dept d where d.id = 1 order by e.id => 1,1;2,1;3,1;4,1;5,1;6,1;7,1;8,1
            select e.id, d.id from Emp e full join Dept d on e.dept = d => 1,1;2,2;3,3;4,1;5,2;6,3;7,1;8,null;null,4
            select e.id, d.name from Emp e right join e.dept d order by d.id, e.id => 1,dept1;4,dept1;7,dept1;2,dept2;5,dept2;3,dept3;6,dept3;null,dept4
            select e from Emp e where (e.age, e.active) = (20, true) => Emp1
            select e from Emp e where (e.name, e.age) in (select x.name, x.age from Emp x where x.active) => Emp1;Emp3;Emp5;Emp7
            select e from Emp e where e.name ilike 'PARK' => Emp3
            select e from Emp e where e.active is true => Emp1;Emp3;Emp5;Emp7
            select e from Emp e where e.bonus is distinct from 10 => Emp1;Emp3;Emp4;Emp5;Emp6;Emp7;Emp8
            select e.id from Emp e where e.age % 2 = 0 => 1;3;5;7
            # strings
            select upper(e.name), lower(e.name), length(e.name) from Emp e order by e.id => KIM,kim,3;LEE,lee,3;PARK,park,4;CHOI,choi,4;KANG,kang,4; YOON , yoon ,6;HAN_A,han_a,5;KIM,kim,3
            select trim(e.name) from Emp e order by e.id => kim;lee;Park;choi;kang;yoon;han_a;kim
            select trim(leading 'k' from e.name) from Emp e order by e.id => im;lee;Park;choi;ang; yoon ;han_a;im
            select trim(trailing 'm' from e.name) from Emp e order by e.id => ki;lee;Park;choi;kang; yoon ;han_a;ki
            select substring(e.name, 2) from Emp e order by e.id => im;ee;ark;hoi;ang;yoon ;an_a;im
            select substring(e.name, 1, 2) from Emp e order by e.id => ki;le;Pa;ch;ka; y;ha;ki
            select locate('i', e.name) from Emp e order by e.id => 2;0;0;4;0;0;0;2
            select locate('i', e.name, 3) from Emp e order by e.id => 0;0;0;4;0;0;0;0
            select position('i' in e.name) from Emp e order by e.id => 2;0;0;4;0;0;0;2
            select replace(e.name, 'k', 'g') from Emp e order by e.id => gim;lee;Parg;choi;gang; yoon ;han_a;gim
            select concat(e.name, '!', e.age) from Emp e order by e.id => kim!20;lee!23;Park!26;choi!29;kang!32; yoon !35;han_a!38;kim!41
            select left(e.name, 2), right(e.name, 2) from Emp e order by e.id => ki,im;le,ee;Pa,rk;ch,oi;ka,ng; y,n ;ha,_a;ki,im
            select lpad(e.name, 6, '*'), rpad(e.name, 6, '*') from Emp e order by e.id => ***kim,kim***;***lee,lee***;**Park,Park**;**choi,choi**;**kang,kang**; yoon , yoon ;*han_a,han_a*;***kim,kim***
            select pad(e.name with 7 leading) from Emp e order by e.id => "    kim;    lee;   Park;   choi;   kang;  yoon ;  han_a;    kim"
            select repeat(e.name, 2) from Emp e order by e.id => kimkim;leelee;ParkPark;choichoi;kangkang; yoon  yoon ;han_ahan_a;kimkim
            select overlay(e.name placing 'X' from 1 for 1) from Emp e order by e.id => Xim;Xee;Xark;Xhoi;Xang;Xyoon ;Xan_a;Xim
            select ltrim(e.name), rtrim(e.name) from Emp e order by e.id => kim,kim;lee,lee;Park,Park;choi,choi;kang,kang;yoon , yoon;han_a,han_a;kim,kim
            select ascii(e.name) from Emp e order by e.id => 107;108;80;99;107;32;104;107
            select cast(e.age as String) from Emp e order by e.id => 20;23;26;29;32;35;38;41
            select str(e.age) from Emp e order by e.id => 20;23;26;29;32;35;38;41
            select listagg(e.name, ',') within group (order by e.id) from Emp e => kim,lee,Park,choi,kang, yoon ,han_a,kim
            # numbers
            select abs(e.rate) from Emp e order by e.id => 2;0.63;0.74;2.11;3.48;4.85;6.22;7.59
            select mod(e.age, 3) from Emp e order by e.id => 2;2;2;2;2;2;2;2
            select sqrt(e.age) from Emp e order by e.id => 4.472136;4.795832;5.09902;5.385165;5.656854;5.91608;6.164414;6.403124
            select round(e.sal, 1) from Emp e order by e.id => 123.6;1123.6;2123.6;3123.6;4123.6;5123.6;6123.6;7123.6
            select round(e.rate) from Emp e order by e.id => -2;-1;1;2;3;5;6;8
            select floor(e.rate), ceiling(e.rate) from Emp e order by e.id => -2,-2;-1,0;0,1;2,3;3,4;4,5;6,7;7,8
            select sign(e.rate) from Emp e order by e.id => -1;-1;1;1;1;1;1;1
            select power(e.age, 2) from Emp e order by e.id => 400;529;676;841;1024;1225;1444;1681
            select exp(1), ln(10) from Emp e where e.id = 1 => 2.718282,2.302585
            select truncate(e.sal, 1) from Emp e order by e.id => 123.5;1123.5;2123.5;3123.5;4123.5;5123.5;6123.5;7123.5
            select greatest(e.age, 30), least(e.age, 30) from Emp e order by e.id => 30,20;30,23;30,26;30,29;32,30;35,30;38,30;41,30
            select ifnull(e.bonus, 0) from Emp e order by e.id => 0;10;20;0;40;50;0;70
            select coalesce(e.bonus, e.age) from Emp e order by e.id => 20;10;20;29;40;50;38;70
            select nullif(e.age, 20) from Emp e order by e.id => null;23;26;29;32;35;38;41
            # H2 has 374.5166666666666666666667: SeonSQL divides DECIMAL to 10 digits
            select e.age / 2, e.sal / 3 from Emp e where e.id = 2 => 11,374.5166666667
            select sum(e.age * 2), max(e.sal), min(e.rate) from Emp e => 488,7123.55,-2
            select -e.age from Emp e order by e.id => -20;-23;-26;-29;-32;-35;-38;-41
            select count(*) filter (where e.age > 30) from Emp e => 4
            select stddev(e.age) from Emp e => 7.348469
            select sum(case when e.active then 1 else 0 end) from Emp e => 4
            # dates and times
            select year(e.hired), month(e.hired), day(e.hired) from Emp e order by e.id => 2024,1,5;2024,2,6;2024,3,7;2024,4,8;2024,5,9;2024,6,10;2024,7,11;2024,8,12
            select hour(e.seen), minute(e.seen), second(e.seen) from Emp e order by e.id => 0,30,15.0;1,30,15.0;2,30,15.0;3,30,15.0;4,30,15.0;5,30,15.0;6,30,15.0;7,30,15.0
            select extract(year from e.seen) from Emp e order by e.id => 2024;2024;2024;2024;2024;2024;2024;2024
            select extract(day of week from e.hired) from Emp e order by e.id => 6;3;5;2;5;2;5;2
            select extract(quarter from e.hired), extract(week from e.hired) from Emp e order by e.id => 1,1;1,6;1,10;2,15;2,19;2,24;3,28;3,33
            select e from Emp e where e.hired > date 2024-03-01 => Emp3;Emp4;Emp5;Emp6;Emp7;Emp8
            select e from Emp e where e.seen > datetime 2024-03-03 00:00:00 => Emp3;Emp4;Emp5;Emp6;Emp7;Emp8
            select e from Emp e where e.hired < local date => Emp1;Emp2;Emp3;Emp4;Emp5;Emp6;Emp7;Emp8
            select e.hired + 1 day from Emp e order by e.id => 2024-01-06;2024-02-07;2024-03-08;2024-04-09;2024-05-10;2024-06-11;2024-07-12;2024-08-13
            select e.seen - 2 hour from Emp e order by e.id => 2024-02-29T22:30:15;2024-03-01T23:30:15;2024-03-03T00:30:15;2024-03-04T01:30:15;2024-03-05T02:30:15;2024-03-06T03:30:15;2024-03-07T04:30:15;2024-03-08T05:30:15
            select e.hired + 1 month from Emp e order by e.id => 2024-02-05;2024-03-06;2024-04-07;2024-05-08;2024-06-09;2024-07-10;2024-08-11;2024-09-12
            select (e.seen - e.boss.seen) by day from Emp e where e.boss is not null order by e.id => 1;2;3;4;5;6;7
            select timestampdiff(day, e.boss.hired, e.hired) from Emp e where e.boss is not null order by e.id => 32;62;94;125;157;188;220
            select timestampadd(day, 3, e.hired) from Emp e order by e.id => 2024-01-08;2024-02-09;2024-03-10;2024-04-11;2024-05-12;2024-06-13;2024-07-14;2024-08-15
            select trunc(e.seen, day) from Emp e order by e.id => 2024-03-01T00:00;2024-03-02T00:00;2024-03-03T00:00;2024-03-04T00:00;2024-03-05T00:00;2024-03-06T00:00;2024-03-07T00:00;2024-03-08T00:00
            select format(e.hired as 'yyyy-MM-dd') from Emp e order by e.id => 2024-01-05;2024-02-06;2024-03-07;2024-04-08;2024-05-09;2024-06-10;2024-07-11;2024-08-12
            select cast(e.seen as LocalDate) from Emp e order by e.id => 2024-03-01;2024-03-02;2024-03-03;2024-03-04;2024-03-05;2024-03-06;2024-03-07;2024-03-08
            select e from Emp e where year(e.hired) = 2024 and month(e.hired) = 2 => Emp2
            select month(e.hired), count(e) from Emp e group by month(e.hired) order by month(e.hired) => 1,1;2,1;3,1;4,1;5,1;6,1;7,1;8,1
            select e.id from Emp e where current_date > e.hired and current_timestamp > e.seen => 1;2;3;4;5;6;7;8
            select e.id from Emp e where local datetime > e.seen => 1;2;3;4;5;6;7;8
            # set operations and subqueries
            select e.name from Emp e where e.id = 1 union select d.name from Dept d => dept1;dept2;dept3;dept4;kim
            select e.name from Emp e union all select d.name from Dept d => " yoon ;Park;choi;dept1;dept2;dept3;dept4;han_a;kang;kim;kim;lee"
            select e.id from Emp e intersect select d.id from Dept d => 1;2;3;4
            select e.id from Emp e except select d.id from Dept d => 5;6;7;8
            (select e.id as i from Emp e union select d.id from Dept d) order by 1 limit 3 => 1;2;3
            select x.n, x.c from (select e.name as n, count(e) as c from Emp e group by e.name) x where x.c > 1 => kim,2
            select d.name, x.c from Dept d join (select e.dept.id as did, count(e) as c from Emp e group by e.dept.id) x on x.did = d.id order by d.id => dept1,3;dept2,2;dept3,2
            with t as (select e.id as id, e.sal as sal from Emp e where e.age > 25) select t.id from t t where t.sal > 3000 order by t.id => 4;5;6;7;8
            select e.id, (select count(x) from Emp x where x.boss = e) from Emp e order by e.id => 1,7;2,0;3,0;4,0;5,0;6,0;7,0;8,0
            # Hibernate does without LATERAL and compares l.nm, so the kim that has no dept matches dept1 too
            select d.id, l.nm from Dept d join lateral (select e.name as nm from Emp e where e.dept = d order by e.id limit 1) l order by d.id => 1,kim;1,kim;2,lee;3,Park
            """)
    @DisplayName("Queries")
    void queries(String hql, String expected) {
        rolledBack(s -> assertEquals(expected, rows(s, hql)));
    }

    @ParameterizedTest
    @CsvSource(delimiterString = "=>", quoteCharacter = '"', textBlock = """
            update Emp e set e.age = e.age + 1 where e.status = 'NEW' => 3 => kim,21,0,1;lee,23,0,2;Park,26,0,3;choi,30,0,1;kang,32,0,2; yoon ,35,0,3;han_a,39,0,1;kim,41,0,null
            update Emp e set e.name = upper(e.name), e.dept.id = 2 where e.id < 3 => 2 => KIM,20,0,2;LEE,23,0,2;Park,26,0,3;choi,29,0,1;kang,32,0,2; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null
            update versioned Emp e set e.age = 1 where e.id = 1 => 1 => kim,1,1,1;lee,23,0,2;Park,26,0,3;choi,29,0,1;kang,32,0,2; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null
            update Emp e set e.age = (select max(x.age) from Emp x) where e.id = 1 => 1 => kim,41,0,1;lee,23,0,2;Park,26,0,3;choi,29,0,1;kang,32,0,2; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null
            update Emp e set e.age = 0 where e.dept.name = 'dept1' => 3 => kim,0,0,1;lee,23,0,2;Park,26,0,3;choi,0,0,1;kang,32,0,2; yoon ,35,0,3;han_a,0,0,1;kim,41,0,null
            delete from Emp e where e.dept.name = 'dept2' => 2 => kim,20,0,1;Park,26,0,3;choi,29,0,1; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null
            delete from Emp e where e.id in (select x.id from Emp x where x.age > 30) => 4 => kim,20,0,1;lee,23,0,2;Park,26,0,3;choi,29,0,1
            insert into Emp (name, age, active, status, version) select e.name, e.age, e.active, e.status, 0 from Emp e where e.id < 3 => 2 => kim,20,0,1;lee,23,0,2;Park,26,0,3;choi,29,0,1;kang,32,0,2; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null;kim,20,0,null;lee,23,0,null
            insert into Emp (name, age, active, status, version) values ('new', 1, true, Status.NEW, 0) => 1 => kim,20,0,1;lee,23,0,2;Park,26,0,3;choi,29,0,1;kang,32,0,2; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null;new,1,0,null
            insert into Emp (id, name, age, active, status, version) values (1, 'dup', 1, true, Status.NEW, 0) on conflict (id) do update set name = excluded.name => 1 => dup,20,0,1;lee,23,0,2;Park,26,0,3;choi,29,0,1;kang,32,0,2; yoon ,35,0,3;han_a,38,0,1;kim,41,0,null
            """)
    @DisplayName("Bulk changes, and nobody else is changed")
    void changes(String hql, int count, String expected) {
        rolledBack(s -> {
            assertEquals(count, s.createMutationQuery(hql).executeUpdate());
            assertEquals(expected, rows(s, "select e.name, e.age, e.version, e.dept.id from Emp e order by e.id"));
        });
    }

    @Test
    @DisplayName("Long texts and long binary columns")
    void longColumns() {
        rolledBack(s -> {
            Texts texts = new Texts();
            texts.id = 1L;
            texts.text = "t".repeat(9000);
            texts.longer = "u";
            texts.data = new byte[] {5, 6, -7};
            store(s, texts);
            Texts found = s.find(Texts.class, 1L);
            assertEquals(texts.text, found.text);
            assertEquals("u", found.longer);
            assertArrayEquals(texts.data, found.data);
        });
    }

    @Test
    @DisplayName("Instant, OffsetDateTime, ZonedDateTime and Duration")
    void zonedTimes() {
        rolledBack(s -> {
            Zoned zoned = new Zoned();
            zoned.id = 1L;
            zoned.instant = Instant.parse("2024-01-02T03:04:05Z");
            zoned.withOffset = OffsetDateTime.parse("2024-01-02T03:04:05+09:00");
            zoned.withZone = ZonedDateTime.parse("2024-01-02T03:04:05Z");
            zoned.duration = Duration.ofMinutes(90);
            store(s, zoned);
            Zoned found = s.find(Zoned.class, 1L);
            assertEquals(zoned.instant, found.instant);
            assertEquals(zoned.withOffset.toInstant(), found.withOffset.toInstant());
            assertEquals(zoned.withZone.toInstant(), found.withZone.toInstant());
            assertEquals(zoned.duration, found.duration);
        });
    }

    @Test
    @DisplayName("byte, short, float, char, BigInteger, UUID and byte[]")
    void basicTypes() {
        rolledBack(s -> {
            Basics basics = new Basics();
            basics.id = 1L;
            basics.b = 7;
            basics.s = 300;
            basics.f = 1.5f;
            basics.c = 'x';
            basics.big = new BigInteger("12345678901234567890");
            basics.uuid = new UUID(1, 2);
            basics.raw = new byte[] {9, 8};
            store(s, basics);
            Basics found = s.find(Basics.class, 1L);
            assertEquals("7 300 1.5 x", found.b + " " + found.s + " " + found.f + " " + found.c);
            assertNull(found.none);
            assertEquals(basics.big, found.big);
            assertEquals(basics.uuid, found.uuid);
            assertArrayEquals(basics.raw, found.raw);
        });
    }

    @Test
    @DisplayName("Basic arrays are not supported: creating the schema fails and names the type")
    void arrays() throws SQLException {
        String own = TestDb.uniqueMemUrl() + ";mode=h2";
        try {
            Throwable failure = assertThrows(SchemaManagementException.class, () -> open(own, ArrayEntity.class).close());
            while (failure.getCause() != null) {
                failure = failure.getCause();
            }
            assertTrue(failure.getMessage().contains("array"), failure.toString());
        } finally {
            TestDb.closeDatabase(own);
        }
    }

    @Test
    @DisplayName("Embedded values, element collections and many-to-many")
    void collections() {
        rolledBack(s -> {
            Member friend = new Member();
            friend.id = 2L;
            Member member = new Member();
            member.id = 1L;
            member.address = new Address();
            member.address.city = "seoul";
            member.tags.addAll(List.of("a", "b"));
            member.steps.addAll(List.of("x", "y", "z"));
            member.scores.put("m", 3);
            member.friends.add(friend);
            store(s, friend, member);
            Member changed = s.find(Member.class, 1L);
            changed.steps.remove(0);
            changed.tags.remove("a");
            s.flush();
            s.clear();
            Member found = s.find(Member.class, 1L);
            assertEquals("seoul", found.address.city);
            assertEquals(Set.of("b"), found.tags);
            assertEquals(List.of("y", "z"), found.steps);
            assertEquals(Map.of("m", 3), found.scores);
            assertEquals(2L, found.friends.iterator().next().id);
            assertEquals("1", rows(s, "select m.id from Member m where 'b' member of m.tags"));
        });
    }

    @Test
    @DisplayName("SINGLE_TABLE inheritance with type() and treat()")
    void singleTable() {
        rolledBack(s -> {
            CardPay card = new CardPay();
            card.id = 1L;
            card.card = "v";
            Pay pay = new Pay();
            pay.id = 2L;
            store(s, card, pay);
            assertInstanceOf(CardPay.class, s.find(Pay.class, 1L));
            assertEquals(List.of(CardPay.class, Pay.class), s.createSelectionQuery("select type(p) from Pay p order by p.id", Class.class).list());
            assertEquals("v", rows(s, "select treat(p as CardPay).card from Pay p where type(p) = CardPay"));
        });
    }

    @Test
    @DisplayName("JOINED inheritance is read through its superclass")
    void joined() {
        rolledBack(s -> {
            Dog dog = new Dog();
            dog.id = 1L;
            dog.name = "d";
            dog.bark = 3;
            Cat cat = new Cat();
            cat.id = 2L;
            cat.lives = 9;
            store(s, dog, cat);
            assertEquals(List.of(Dog.class, Cat.class), s.createSelectionQuery("select type(a) from Animal a order by a.id", Class.class).list());
            Dog found = assertInstanceOf(Dog.class, s.find(Animal.class, 1L));
            assertEquals("d3", found.name + found.bark);
            assertEquals(9, assertInstanceOf(Cat.class, s.find(Animal.class, 2L)).lives);
        });
    }

    @Test
    @DisplayName("Composite ids in a collection, in a path and in IN (SELECT ..)")
    void compositeIds() {
        rolledBack(s -> {
            Ord ord = new Ord();
            ord.id = new OrderKey(1L, 2L);
            ord.memo = "m";
            Ord empty = new Ord();
            empty.id = new OrderKey(2L, 1L);
            OrdLine line = new OrdLine();
            line.id = 1L;
            line.qty = 3;
            line.ord = ord;
            ord.lines.add(line);
            store(s, ord, empty);
            assertEquals(1, s.find(Ord.class, ord.id).lines.size());
            assertEquals("3", rows(s, "select l.qty from OrdLine l where l.ord.memo = 'm'"));
            assertEquals("m", rows(s, "select o.memo from Ord o where o.id in (select l.ord.id from OrdLine l)"));
        });
    }

    @Test
    @DisplayName("Ids from a sequence and from a table, beyond one allocation")
    void generatedIds() {
        rolledBack(s -> {
            for (int i = 0; i < 60; i++) {
                s.persist(new FromSequence());
                s.persist(new FromTable());
            }
            s.flush();
            assertEquals("60,1,60", rows(s, "select count(e), min(e.id), max(e.id) from FromSequence e"));
            assertEquals("60,1,60", rows(s, "select count(e), min(e.id), max(e.id) from FromTable e"));
        });
    }

    @Test
    @DisplayName("@Formula, @ColumnDefault, @CreationTimestamp and @NaturalId")
    void generatedValues() {
        rolledBack(s -> {
            store(s, product(1));
            Product found = s.bySimpleNaturalId(Product.class).load("c1");
            assertEquals(4, found.total);
            assertNotNull(found.made);
            s.createNativeMutationQuery("insert into Product (id, a, b, made, code) values (2, 0, 0, current_timestamp, 'd')").executeUpdate();
            assertEquals("x", s.find(Product.class, 2L).kind);
        });
    }

    @Test
    @DisplayName("A value that is too long is a DataException")
    void tooLong() {
        rolledBack(s -> assertThrows(DataException.class, () -> s.createNativeMutationQuery(
                "insert into Product (id, a, b, made, code) values (1, 1, 1, current_timestamp, '12345678901')").executeUpdate()));
    }

    @Test
    @DisplayName("PESSIMISTIC_READ, and a scroll to the last row")
    void lockAndScroll() {
        rolledBack(s -> {
            store(s, product(1), product(2), product(3));
            assertEquals("c1", s.find(Product.class, 1L, LockModeType.PESSIMISTIC_READ).code);
            try (ScrollableResults<Product> all = s.createSelectionQuery("from Product order by id", Product.class).scroll()) {
                assertTrue(all.last());
                assertEquals(3L, all.get().id);
            }
        });
    }

    private static Product product(int number) {
        Product product = new Product();
        product.id = (long) number;
        product.a = number;
        product.b = 3;
        product.code = "c" + number;
        return product;
    }
}
