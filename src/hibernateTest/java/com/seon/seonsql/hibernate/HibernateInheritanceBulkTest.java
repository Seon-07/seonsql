package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.SecondaryTable;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** HQL that changes many rows of entities with several tables: JOINED and TABLE_PER_CLASS inheritance and @SecondaryTable. */
@Timeout(120)
class HibernateInheritanceBulkTest {
    private static final String ANIMALS = "1:d1:1,2:d2:2,3:c3/9,4:p4:4:40,5:d5:5";
    private static final String ITEMS = "1:i1:t1,2:i2:null,3:i3:t3";
    private static final String SHAPES = "1:c1:1,2:c2:2,11:s1/1,12:s2/2";

    @Entity(name = "Person")
    static class Person {
        @Id
        Long id;
        String name;
    }

    @Entity(name = "Animal")
    @Inheritance(strategy = InheritanceType.JOINED)
    static class Animal {
        @Id
        Long id;
        String name;
        @ManyToOne(fetch = FetchType.LAZY)
        Person owner;

        @Override
        public String toString() {
            return id + ":" + name;
        }
    }

    @Entity(name = "Dog")
    static class Dog extends Animal {
        int bark;

        @Override
        public String toString() {
            return super.toString() + ":" + bark;
        }
    }

    @Entity(name = "Puppy")
    static class Puppy extends Dog {
        int weeks;

        @Override
        public String toString() {
            return super.toString() + ":" + weeks;
        }
    }

    @Entity(name = "Cat")
    static class Cat extends Animal {
        int lives;

        @Override
        public String toString() {
            return super.toString() + "/" + lives;
        }
    }

    @Entity(name = "Item")
    @SecondaryTable(name = "ItemText")
    static class Item {
        @Id
        Long id;
        String name;
        @ManyToOne(fetch = FetchType.LAZY)
        Person owner;
        @Column(table = "ItemText")
        String text;

        @Override
        public String toString() {
            return id + ":" + name + ":" + text;
        }
    }

    @Entity(name = "Shape")
    @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
    abstract static class Shape {
        @Id
        Long id;
        String name;
        @ManyToOne(fetch = FetchType.LAZY)
        Person owner;
    }

    @Entity(name = "Circle")
    static class Circle extends Shape {
        int r;

        @Override
        public String toString() {
            return id + ":" + name + ":" + r;
        }
    }

    @Entity(name = "Square")
    static class Square extends Shape {
        int w;

        @Override
        public String toString() {
            return id + ":" + name + "/" + w;
        }
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        Configuration cfg = new Configuration();
        for (Class<?> entity : List.of(Person.class, Animal.class, Dog.class, Puppy.class, Cat.class, Item.class, Shape.class,
                Circle.class, Square.class)) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", "create");
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        factory = cfg.buildSessionFactory();
        factory.inTransaction(HibernateInheritanceBulkTest::seed);
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    private static void seed(Session s) {
        Person kim = new Person();
        kim.id = 1L;
        kim.name = "kim";
        s.persist(kim);
        Person lee = new Person();
        lee.id = 2L;
        lee.name = "lee";
        s.persist(lee);

        Puppy puppy = new Puppy();
        puppy.weeks = 40;
        Cat cat = new Cat();
        cat.lives = 9;
        animal(s, dog(new Dog(), 1), 1, "d1", kim);
        animal(s, dog(new Dog(), 2), 2, "d2", lee);
        animal(s, cat, 3, "c3", kim);
        animal(s, dog(puppy, 4), 4, "p4", kim);
        animal(s, dog(new Dog(), 5), 5, "d5", null);

        for (int i = 1; i <= 3; i++) {
            Item item = new Item();
            item.id = (long) i;
            item.name = "i" + i;
            item.owner = i == 2 ? lee : kim;
            // without a text there is no row in the secondary table
            item.text = i == 2 ? null : "t" + i;
            s.persist(item);
        }
        for (int i = 1; i <= 2; i++) {
            Circle circle = new Circle();
            circle.id = (long) i;
            circle.name = "c" + i;
            circle.r = i;
            circle.owner = i == 1 ? kim : lee;
            s.persist(circle);
            Square square = new Square();
            square.id = i + 10L;
            square.name = "s" + i;
            square.w = i;
            square.owner = i == 1 ? kim : null;
            s.persist(square);
        }
    }

    private static Dog dog(Dog dog, int bark) {
        dog.bark = bark;
        return dog;
    }

    private static void animal(Session s, Animal animal, long id, String name, Person owner) {
        animal.id = id;
        animal.name = name;
        animal.owner = owner;
        s.persist(animal);
    }

    private static String all(Session s, String entity) {
        return s.createSelectionQuery("from " + entity + " x order by x.id", Object.class).getResultList().stream().map(String::valueOf)
                .collect(Collectors.joining(","));
    }

    /** Runs the statement twice, once with a rollback and once with a commit. */
    private void check(String entity, String before, String hql, int count, String after) {
        try (Session s = factory.openSession()) {
            Transaction tx = s.beginTransaction();
            assertEquals(count, s.createMutationQuery(hql).executeUpdate());
            assertEquals(after, all(s, entity));
            tx.rollback();
        }
        assertEquals(before, factory.fromTransaction(s -> all(s, entity)));
        factory.inTransaction(s -> assertEquals(count, s.createMutationQuery(hql).executeUpdate()));
        assertEquals(after, factory.fromTransaction(s -> all(s, entity)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            update Dog d set d.name = concat(d.name, '!'), d.bark = d.bark + 10 where d.bark < 5 | 3 | 1:d1!:11,2:d2!:12,3:c3/9,4:p4!:14:40,5:d5:5
            update Puppy p set p.name = 'q', p.bark = 0, p.weeks = p.weeks + 1 | 1 | 1:d1:1,2:d2:2,3:c3/9,4:q:0:41,5:d5:5
            update Animal a set a.name = 'z' where a.owner.name = 'kim' | 3 | 1:z:1,2:d2:2,3:z/9,4:z:4:40,5:d5:5
            update Dog d set d.bark = 7, d.owner = null where d.owner.name = 'lee' | 1 | 1:d1:1,2:d2:7,3:c3/9,4:p4:4:40,5:d5:5
            update Dog d set d.bark = (select count(i) from Item i where i.id < d.bark) | 4 | 1:d1:0,2:d2:1,3:c3/9,4:p4:3:40,5:d5:3
            update Dog d set d.bark = 7, d.name = 'none' where d.owner.name = 'none' | 0 | 1:d1:1,2:d2:2,3:c3/9,4:p4:4:40,5:d5:5
            delete from Dog d where d.owner.name = 'kim' | 2 | 2:d2:2,3:c3/9,5:d5:5
            delete from Animal a where a.owner is null or a.name = 'c3' | 2 | 1:d1:1,2:d2:2,4:p4:4:40
            delete from Puppy p where p.weeks > 1 and p.bark > 1 | 1 | 1:d1:1,2:d2:2,3:c3/9,5:d5:5
            delete from Cat c where c.lives = 0 | 0 | 1:d1:1,2:d2:2,3:c3/9,4:p4:4:40,5:d5:5
            """)
    @DisplayName("JOINED: columns of the subclass and of its superclass, conditions on both and on an association")
    void joined(String hql, int count, String after) {
        check("Animal", ANIMALS, hql, count, after);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            update Item i set i.name = 'n', i.text = 'new' where i.owner.name = 'kim' | 2 | 1:n:new,2:i2:null,3:n:new
            update Item i set i.text = 'new' | 3 | 1:i1:new,2:i2:new,3:i3:new
            update Item i set i.name = concat(i.name, '!') where i.text = 't3' | 1 | 1:i1:t1,2:i2:null,3:i3!:t3
            update Item i set i.text = null where i.id = 1 | 1 | 1:i1:null,2:i2:null,3:i3:t3
            update Item i set i.text = 'new' where i.owner.name = 'none' | 0 | 1:i1:t1,2:i2:null,3:i3:t3
            delete from Item i where i.text = 't1' | 1 | 2:i2:null,3:i3:t3
            delete from Item i where i.owner.name = 'lee' | 1 | 1:i1:t1,3:i3:t3
            delete from Item i where i.text = 'none' | 0 | 1:i1:t1,2:i2:null,3:i3:t3
            """)
    @DisplayName("@SecondaryTable: columns of both tables, also for an entity that has no row in the second one")
    void secondaryTable(String hql, int count, String after) {
        check("Item", ITEMS, hql, count, after);
        assertEquals(0L, factory.<Long>fromTransaction(s -> s.createNativeQuery(
                "select count(*) from ItemText t where not exists (select 1 from Item i where i.id = t.id)", Long.class).getSingleResult()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            update Shape s set s.name = 'z' where s.owner.name = 'kim' | 2 | 1:z:1,2:c2:2,11:z/1,12:s2/2
            update Circle c set c.name = 'y', c.r = c.r * 10 | 2 | 1:y:10,2:y:20,11:s1/1,12:s2/2
            update Square q set q.w = 0 where q.owner.name = 'lee' | 0 | 1:c1:1,2:c2:2,11:s1/1,12:s2/2
            delete from Shape s where s.owner.name = 'kim' | 2 | 2:c2:2,12:s2/2
            delete from Circle c where c.r > 1 and c.owner.name = 'lee' | 1 | 1:c1:1,11:s1/1,12:s2/2
            delete from Shape s where s.id > 100 | 0 | 1:c1:1,2:c2:2,11:s1/1,12:s2/2
            """)
    @DisplayName("TABLE_PER_CLASS: through the superclass and through a subclass")
    void tablePerClass(String hql, int count, String after) {
        check("Shape", SHAPES, hql, count, after);
    }

    @Test
    @DisplayName("Several statements of one transaction do not see the ids of each other, and a rollback takes all of them back")
    void rollback() {
        try (Session s = factory.openSession()) {
            Transaction tx = s.beginTransaction();
            assertEquals(3, s.createMutationQuery("update Animal a set a.name = 'z' where a.owner.name = 'kim'").executeUpdate());
            assertEquals(1, s.createMutationQuery("update Dog d set d.name = 'y', d.bark = 0 where d.id = 2").executeUpdate());
            assertEquals(1, s.createMutationQuery("delete from Dog d where d.name = 'y'").executeUpdate());
            assertEquals(3, s.createMutationQuery("update Item i set i.name = 'n', i.text = 'n'").executeUpdate());
            assertEquals(4, s.createMutationQuery("delete from Shape").executeUpdate());
            assertEquals("1:z:1,3:z/9,4:z:4:40,5:d5:5 1:n:n,2:n:n,3:n:n ", all(s, "Animal") + " " + all(s, "Item") + " " + all(s, "Shape"));
            tx.rollback();
        }
        assertEquals(ANIMALS + " " + ITEMS + " " + SHAPES, factory.fromTransaction(s ->
                all(s, "Animal") + " " + all(s, "Item") + " " + all(s, "Shape")));
        factory.inTransaction(s -> assertEquals(4, s.createMutationQuery("delete from Dog").executeUpdate()));
        assertEquals("3:c3/9", factory.fromTransaction(s -> all(s, "Animal")));
    }

    @Test
    @DisplayName("Two threads that change the same hierarchy at once each change their own rows, and no change of the common row is lost")
    void concurrentUpdates() throws Exception {
        int rounds = 30;
        List<List<Long>> ids = List.of(List.of(1L, 4L, 5L), List.of(2L, 5L));
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> threads = new ArrayList<>();
            for (List<Long> own : ids) {
                threads.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < rounds; i++) {
                        factory.inTransaction(s -> assertEquals(own.size(), s.createMutationQuery(
                                "update Dog d set d.name = 'n', d.bark = d.bark + 1 where d.id in :ids")
                                .setParameter("ids", own).executeUpdate()));
                    }
                    return null;
                }));
            }
            for (Future<?> thread : threads) {
                thread.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals("1:n:31,2:n:32,3:c3/9,4:n:34:40,5:n:65", factory.fromTransaction(s -> all(s, "Animal")));
    }
}
