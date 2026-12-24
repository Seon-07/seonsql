package com.seon.seonsql.hibernate;

import com.seon.seonsql.hibernate.ZestModel.Auction;
import com.seon.seonsql.hibernate.ZestModel.AuctionDuration;
import com.seon.seonsql.hibernate.ZestModel.AuctionStatus;
import com.seon.seonsql.hibernate.ZestModel.Bid;
import com.seon.seonsql.hibernate.ZestModel.Drop;
import com.seon.seonsql.hibernate.ZestModel.DropEntry;
import com.seon.seonsql.hibernate.ZestModel.DropEntryStatus;
import com.seon.seonsql.hibernate.ZestModel.DropStatus;
import com.seon.seonsql.hibernate.ZestModel.DropType;
import com.seon.seonsql.hibernate.ZestModel.Faq;
import com.seon.seonsql.hibernate.ZestModel.Inquiry;
import com.seon.seonsql.hibernate.ZestModel.InquiryDropRequest;
import com.seon.seonsql.hibernate.ZestModel.InquiryStatus;
import com.seon.seonsql.hibernate.ZestModel.Notice;
import com.seon.seonsql.hibernate.ZestModel.Notification;
import com.seon.seonsql.hibernate.ZestModel.NotificationCategory;
import com.seon.seonsql.hibernate.ZestModel.NotificationSetting;
import com.seon.seonsql.hibernate.ZestModel.NotificationType;
import com.seon.seonsql.hibernate.ZestModel.PlatformRevenue;
import com.seon.seonsql.hibernate.ZestModel.PlatformRevenueType;
import com.seon.seonsql.hibernate.ZestModel.PointHistory;
import com.seon.seonsql.hibernate.ZestModel.PointRefType;
import com.seon.seonsql.hibernate.ZestModel.PointTransactionType;
import com.seon.seonsql.hibernate.ZestModel.PointWallet;
import com.seon.seonsql.hibernate.ZestModel.User;
import com.seon.seonsql.hibernate.ZestModel.UserRole;
import com.seon.seonsql.hibernate.ZestModel.UserStatus;
import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.support.ZestRevenueSql;
import com.seon.seonsql.support.ZestRevenueSql.Period;
import jakarta.persistence.LockModeType;
import org.hibernate.Hibernate;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.query.NativeQuery;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the mappings and query shapes of the zest application on Hibernate ORM 7 with H2Dialect detection. */
@Timeout(120)
class HibernateCompatTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 12, 0, 0, 123_000_000);
    private static final String LONG_TEXT = "\uD55C\uAE00 description ".repeat(1_000);

    /** seonsql stores uuid as VARCHAR and reports it that way, which validate rejects for the default UUID mapping. */
    private static final Map<String, String> UUID_AS_VARCHAR = Map.of("hibernate.type.preferred_uuid_jdbc_type", "VARCHAR");

    private final List<String> executedSql = new CopyOnWriteArrayList<>();
    private final List<String> openedUrls = new ArrayList<>();
    private SessionFactory factory;

    private User seller;
    private User alice;
    private User bob;
    private Auction camera;
    private Auction bag;
    private Auction watch;

    @AfterEach
    void tearDown() throws SQLException {
        if (factory != null) {
            factory.close();
        }
        for (String url : openedUrls) {
            TestDb.closeDatabase(url);
        }
    }

    private SessionFactory open(String url, String password, String ddlMode) {
        return open(url, password, ddlMode, Map.of());
    }

    /** A DDL failure fails the test instead of being logged and skipped, which is the Hibernate default. */
    private SessionFactory open(String url, String password, String ddlMode, Map<String, String> settings) {
        Configuration cfg = new Configuration();
        for (Class<?> entity : ZestModel.ENTITIES) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "zest");
        cfg.setProperty("hibernate.connection.password", password);
        cfg.setProperty("hibernate.hbm2ddl.auto", ddlMode);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        cfg.setProperty("hibernate.physical_naming_strategy",
                "org.hibernate.boot.model.naming.PhysicalNamingStrategySnakeCaseImpl");
        cfg.getProperties().put("hibernate.session_factory.statement_inspector", (StatementInspector) sql -> {
            executedSql.add(sql);
            return sql;
        });
        settings.forEach(cfg::setProperty);
        return cfg.buildSessionFactory();
    }

    private void openSeeded() {
        String url = TestDb.uniqueMemUrl();
        openedUrls.add(url);
        factory = open(url + ";mode=h2", TestDb.license(), "create");
        factory.inTransaction(this::seed);
        executedSql.clear();
    }

    private static <T extends ZestModel.BaseEntity> T persist(Session s, T entity, LocalDateTime createdAt) {
        entity.createdAt = createdAt;
        s.persist(entity);
        return entity;
    }

    private static User user(String email, String nickname) {
        User u = new User();
        u.email = email;
        u.password = "hash";
        u.nickname = nickname;
        u.status = UserStatus.ACTIVE;
        u.role = UserRole.USER;
        return u;
    }

    private static Auction auction(User seller, String title, String category, AuctionStatus status, LocalDateTime startAt) {
        Auction a = new Auction();
        a.seller = seller;
        a.title = title;
        a.description = LONG_TEXT;
        a.categoryCode = category;
        a.startPrice = 10_000L;
        a.currentPrice = 10_000L;
        a.duration = AuctionDuration.HOURS_24;
        a.startAt = startAt;
        a.endAt = startAt.plusHours(24);
        a.status = status;
        return a;
    }

    private static Bid bid(Auction auction, User bidder, long amount, int number) {
        Bid b = new Bid();
        b.auction = auction;
        b.bidder = bidder;
        b.bidAmount = amount;
        b.bidderNumber = number;
        return b;
    }

    private static PointWallet wallet(User owner, long balance) {
        PointWallet w = new PointWallet();
        w.user = owner;
        w.balance = balance;
        return w;
    }

    private static PointHistory history(User owner, PointTransactionType type, long amount) {
        PointHistory h = new PointHistory();
        h.user = owner;
        h.type = type;
        h.amount = amount;
        h.balanceAfter = 0L;
        h.refType = PointRefType.AUCTION;
        h.description = type.name();
        return h;
    }

    private static PlatformRevenue revenue(Auction source, PlatformRevenueType type, long amount, LocalDateTime occurredAt) {
        PlatformRevenue r = new PlatformRevenue();
        r.revenueType = type;
        r.amount = amount;
        r.feeRate = 10;
        r.duration = source.duration;
        r.categoryCode = source.categoryCode;
        r.refType = PointRefType.AUCTION;
        r.refId = source.id;
        r.seller = source.seller;
        r.occurredAt = occurredAt;
        r.description = type.name();
        return r;
    }

    private static Notification notification(User owner, String title, boolean isRead) {
        Notification n = new Notification();
        n.user = owner;
        n.category = NotificationCategory.AUCTION;
        n.type = NotificationType.AUCTION_OUTBID;
        n.title = title;
        n.message = "message";
        n.isRead = isRead;
        return n;
    }

    private static DropEntry dropEntry(Drop drop, User user) {
        DropEntry e = new DropEntry();
        e.drop = drop;
        e.user = user;
        e.status = DropEntryStatus.APPLIED;
        return e;
    }

    private static Inquiry inquiry(User author, String title, InquiryStatus status) {
        Inquiry i = new Inquiry();
        i.user = author;
        i.categoryCode = "DROP_REQUEST";
        i.title = title;
        i.content = "content";
        i.status = status;
        return i;
    }

    private static InquiryDropRequest dropRequest(Inquiry inquiry) {
        InquiryDropRequest r = new InquiryDropRequest();
        r.inquiry = inquiry;
        r.dropType = DropType.RAFFLE;
        r.totalQuantity = 50;
        r.feeAmount = 15_000L;
        return r;
    }

    private static Faq faq(String question, String category, int sortOrder, boolean isVisible) {
        Faq f = new Faq();
        f.question = question;
        f.answer = "answer";
        f.categoryCode = category;
        f.sortOrder = sortOrder;
        f.isVisible = isVisible;
        return f;
    }

    private static Notice notice(String title, boolean isPinned) {
        Notice n = new Notice();
        n.title = title;
        n.content = LONG_TEXT;
        n.isPinned = isPinned;
        return n;
    }

    private void seed(Session s) {
        seller = persist(s, user("Seller_1@Zest.io", "\uD310\uB9E4\uC790"), NOW.minusDays(30));
        alice = persist(s, user("alice@zest.io", "100%_off"), NOW.minusDays(20));
        bob = persist(s, user("bob@zest.io", "Bob"), NOW.minusDays(10));

        camera = persist(s, auction(seller, "Vintage Camera", "CAMERA", AuctionStatus.OPEN, NOW.minusDays(2)), NOW.minusDays(3));
        bag = persist(s, auction(seller, "camera bag", "CAMERA", AuctionStatus.READY, NOW.minusHours(1)), NOW.minusDays(2));
        watch = auction(alice, "Old Watch", "WATCH", AuctionStatus.WON, NOW.minusDays(5));
        watch.duration = AuctionDuration.HOURS_48;
        watch.highestBidderId = bob.id;
        watch.payDeadlineAt = NOW.minusMinutes(1);
        persist(s, watch, NOW.minusDays(1));

        persist(s, bid(camera, alice, 10_500L, 1), NOW.minusHours(5));
        persist(s, bid(camera, bob, 11_100L, 2), NOW.minusHours(4));
        persist(s, bid(camera, alice, 12_000L, 1), NOW.minusHours(3));

        persist(s, wallet(alice, 50_000L), NOW);
        persist(s, wallet(bob, 30_000L), NOW);

        persist(s, history(alice, PointTransactionType.AUCTION_SETTLE, 7_000L), NOW.minusHours(2));
        persist(s, history(alice, PointTransactionType.DEPOSIT_FORFEIT_SETTLE, 3_000L), NOW.minusDays(40));
        persist(s, history(alice, PointTransactionType.BID_DEPOSIT_HOLD, -500L), NOW.minusHours(1));
        persist(s, history(bob, PointTransactionType.AUCTION_SETTLE, 100L), NOW);

        persist(s, revenue(camera, PlatformRevenueType.TRADE_COMMISSION, 1_000L, NOW.minusDays(1)), NOW);
        persist(s, revenue(watch, PlatformRevenueType.TRADE_COMMISSION, 500L, NOW.minusHours(6)), NOW);
        persist(s, revenue(watch, PlatformRevenueType.CANCEL_PENALTY, 2_000L, NOW.minusHours(5)), NOW);
        persist(s, revenue(camera, PlatformRevenueType.CANCEL_PENALTY, 9_999L, NOW.minusDays(60)), NOW);

        persist(s, notification(alice, "first", true), NOW.minusHours(3));
        persist(s, notification(alice, "second", false), NOW.minusHours(2));
        persist(s, notification(alice, "third", false), NOW.minusHours(1));
        persist(s, notification(bob, "other", false), NOW);

        NotificationSetting setting = new NotificationSetting();
        setting.user = alice;
        setting.auctionEnabled = true;
        setting.dropEnabled = false;
        setting.inquiryEnabled = true;
        persist(s, setting, NOW);

        Drop drop = new Drop();
        drop.title = "Sticker drop";
        drop.description = "free stickers";
        drop.dropType = DropType.FIRST_COME;
        drop.totalQuantity = 10;
        drop.remainingQuantity = 8;
        drop.status = DropStatus.OPEN;
        drop.startAt = NOW.minusDays(1);
        drop.endAt = NOW.minusMinutes(5);
        drop.applicantCount = 2L;
        persist(s, drop, NOW);
        persist(s, dropEntry(drop, alice), NOW.minusMinutes(2));
        persist(s, dropEntry(drop, bob), NOW.minusMinutes(1));

        Inquiry withRequest = persist(s, inquiry(alice, "with request", InquiryStatus.WAITING), NOW.minusHours(2));
        persist(s, inquiry(bob, "plain", InquiryStatus.ANSWERED), NOW.minusHours(1));
        persist(s, dropRequest(withRequest), NOW);

        persist(s, faq("How to bid?", "BID", 1, true), NOW.minusHours(3));
        persist(s, faq("How to pay?", "BID", 2, false), NOW.minusHours(2));
        persist(s, faq("How to ship?", "SHIP", 1, true), NOW.minusHours(1));

        persist(s, notice("pinned", true), NOW.minusDays(9));
        persist(s, notice("recent", false), NOW.minusDays(1));
    }

    private static List<String> schemaObjects(String url) throws SQLException {
        TreeSet<String> objects = new TreeSet<>();
        try (Connection conn = TestDb.connect(url)) {
            DatabaseMetaData md = conn.getMetaData();
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = md.getTables(null, null, "%", new String[]{"TABLE"})) {
                while (rs.next()) {
                    tables.add(rs.getString("TABLE_NAME"));
                }
            }
            for (String table : tables) {
                try (ResultSet rs = md.getColumns(null, null, table, "%")) {
                    while (rs.next()) {
                        objects.add("column " + table + "." + rs.getString("COLUMN_NAME") + " " + rs.getString("TYPE_NAME"));
                    }
                }
                try (ResultSet rs = md.getIndexInfo(null, null, table, false, true)) {
                    while (rs.next()) {
                        objects.add("index " + table + "." + rs.getString("INDEX_NAME") + " " + rs.getInt("ORDINAL_POSITION")
                                + " " + rs.getString("COLUMN_NAME") + " nonUnique=" + rs.getBoolean("NON_UNIQUE"));
                    }
                }
                try (ResultSet rs = md.getImportedKeys(null, null, table)) {
                    while (rs.next()) {
                        objects.add("fk " + table + "." + rs.getString("FK_NAME") + " " + rs.getString("FKCOLUMN_NAME")
                                + " -> " + rs.getString("PKTABLE_NAME"));
                    }
                }
            }
        }
        return new ArrayList<>(objects);
    }

    @Test
    @DisplayName("create and update work on a reopened file database, validate needs UUIDs mapped to VARCHAR and sees a lost column")
    void schemaModes(@TempDir Path dir) throws SQLException {
        // given
        String url = TestDb.fileUrl(dir, "zest");
        openedUrls.add(url);
        String h2Url = url + ";mode=h2";
        open(h2Url, TestDb.license(), "create").close();
        List<String> created = schemaObjects(url);
        TestDb.closeDatabase(url);

        // when
        open(h2Url, TestDb.license(), "update").close();
        List<String> updated = schemaObjects(url);
        TestDb.closeDatabase(url);
        SchemaManagementException defaultUuid = assertThrows(SchemaManagementException.class,
                () -> open(h2Url, TestDb.license(), "validate").close());
        open(h2Url, TestDb.license(), "validate", UUID_AS_VARCHAR).close();
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE users DROP COLUMN recipient_phone");
        }
        SchemaManagementException missing = assertThrows(SchemaManagementException.class,
                () -> open(h2Url, TestDb.license(), "validate", UUID_AS_VARCHAR).close());
        open(h2Url, TestDb.license(), "update").close();
        open(h2Url, TestDb.license(), "validate", UUID_AS_VARCHAR).close();

        // then
        assertEquals(12, created.stream().filter(o -> o.startsWith("fk ")).count(), String.join("\n", created));
        assertTrue(created.contains("index auctions.idx_auctions_status_end_at 2 end_at nonUnique=true"),
                String.join("\n", created));
        assertEquals(created, updated);
        assertTrue(defaultUuid.getMessage().contains("expecting [uuid"), defaultUuid.getMessage());
        assertTrue(missing.getMessage().contains("recipient_phone"), missing.getMessage());
        assertEquals(created, schemaObjects(url));
    }

    @Test
    @DisplayName("update builds the whole schema on an empty database")
    void updateOnEmptyDatabase() throws SQLException {
        // given
        String url = TestDb.uniqueMemUrl();
        openedUrls.add(url);

        // when
        factory = open(url + ";mode=h2", TestDb.license(), "update");
        factory.inTransaction(this::seed);

        // then
        assertEquals(3L, factory.<Long>fromSession(s -> s.createQuery("select count(a) from Auction a", Long.class).getSingleResult()));
        assertTrue(schemaObjects(url).contains("index drop_entries.uk_drop_entries_drop_user 2 user_id nonUnique=false"),
                String.join("\n", schemaObjects(url)));
    }

    @Test
    @Timeout(60)
    @DisplayName("update alternates DDL and metadata reads while another connection keeps changing its own table")
    void updateBesideOtherDdl() throws Exception {
        // given
        String url = TestDb.uniqueMemUrl();
        openedUrls.add(url);
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE other (id INT PRIMARY KEY)");
        }
        AtomicBoolean isStopped = new AtomicBoolean();
        CompletableFuture<Void> changes = CompletableFuture.runAsync(() -> {
            try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
                while (!isStopped.get()) {
                    st.execute("ALTER TABLE other ADD COLUMN extra INT");
                    st.execute("ALTER TABLE other DROP COLUMN extra");
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        // when
        try {
            open(url + ";mode=h2", TestDb.license(), "update").close();
            open(url + ";mode=h2", TestDb.license(), "update").close();
        } finally {
            isStopped.set(true);
            changes.get(30, TimeUnit.SECONDS);
        }

        // then
        List<String> objects = schemaObjects(url);
        assertEquals(12, objects.stream().filter(o -> o.startsWith("fk ")).count(), String.join("\n", objects));
        assertTrue(objects.contains("index auctions.idx_auctions_status_end_at 2 end_at nonUnique=true"),
                String.join("\n", objects));
    }

    @Test
    @DisplayName("Rows written with either UUID mapping are found, updated and joined with the other one")
    void uuidMappingsShareTheStoredForm() {
        // given
        openSeeded();

        // when
        try (SessionFactory asVarchar = open(openedUrls.get(0) + ";mode=h2", TestDb.license(), "validate", UUID_AS_VARCHAR)) {
            asVarchar.inTransaction(s -> {
                PointWallet held = s.createQuery("select pw from PointWallet pw where pw.user.id = :userId", PointWallet.class)
                        .setParameter("userId", alice.id).setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
                held.balance = 1L;
                assertEquals(bob.id, s.find(Auction.class, watch.id).highestBidderId);
                s.persist(bid(s.getReference(Auction.class, bag.id), s.getReference(User.class, bob.id), 10_100L, 1));
            });
        }

        // then
        factory.inSession(s -> {
            assertEquals(1L, s.createQuery("select w.balance from PointWallet w where w.user.id in ?1", Long.class)
                    .setParameter(1, List.of(alice.id)).getSingleResult());
            assertEquals("bob@zest.io", s.createQuery("select b.bidder.email from Bid b where b.auction.id = ?1", String.class)
                    .setParameter(1, bag.id).getSingleResult());
        });
    }

    @Test
    @DisplayName("Every mapped type survives insert, read, dirty update and delete")
    void crud() {
        // given
        openSeeded();

        // when
        factory.inTransaction(s -> {
            Auction a = s.find(Auction.class, camera.id);
            a.status = AuctionStatus.ON_HOLD;
            a.holdReason = "reason";
            a.currentPrice = Long.MAX_VALUE;
            a.highestBidderId = null;
            s.remove(s.createQuery("select n from Notice n where n.isPinned = true", Notice.class).getSingleResult());
        });

        // then
        factory.inSession(s -> {
            Auction held = s.find(Auction.class, camera.id);
            assertEquals(AuctionStatus.ON_HOLD, held.status);
            assertEquals("reason", held.holdReason);
            assertEquals(Long.MAX_VALUE, held.currentPrice);
            assertEquals(LONG_TEXT, held.description);
            assertEquals(NOW.minusDays(2), held.startAt);
            assertNull(held.payDeadlineAt);

            Auction won = s.find(Auction.class, watch.id);
            assertEquals(bob.id, won.highestBidderId);
            assertEquals(AuctionDuration.HOURS_48, won.duration);
            assertFalse(won.isDeleted);

            Drop drop = s.createQuery("select d from Drop d", Drop.class).getSingleResult();
            assertEquals(8, drop.remainingQuantity);
            assertEquals(2L, drop.applicantCount);
            assertEquals(List.of("recent"), s.createQuery("select n.title from Notice n", String.class).getResultList());
            assertNull(s.find(User.class, UUID.randomUUID()));
        });
    }

    @Test
    @DisplayName("Fetch joins load the association and a lazy association loads on first use")
    void associations() {
        // given
        openSeeded();

        factory.inSession(s -> {
            // when
            Auction fetched = s.createQuery("select auction from Auction auction inner join fetch auction.seller as user "
                    + "where auction.id = ?1", Auction.class).setParameter(1, camera.id).getSingleResult();
            List<Bid> myBids = s.createQuery("select bid from Bid bid inner join fetch bid.auction as auction "
                            + "where bid.bidder.id = ?1 order by bid.createdAt desc", Bid.class)
                    .setParameter(1, alice.id).setFirstResult(0).setMaxResults(10).getResultList();
            List<DropEntry> entries = s.createQuery("select dropEntry from DropEntry dropEntry "
                            + "inner join fetch dropEntry.user as user where dropEntry.drop.title = ?1 and dropEntry.status = ?2 "
                            + "order by dropEntry.createdAt asc", DropEntry.class)
                    .setParameter(1, "Sticker drop").setParameter(2, DropEntryStatus.APPLIED).getResultList();

            // then
            assertTrue(Hibernate.isInitialized(fetched.seller));
            assertEquals(List.of(12_000L, 10_500L), myBids.stream().map(b -> b.bidAmount).toList());
            assertEquals("Vintage Camera", myBids.get(0).auction.getTitle());
            assertEquals(List.of("alice@zest.io", "bob@zest.io"), entries.stream().map(e -> e.user.getEmail()).toList());
            assertFalse(Hibernate.isInitialized(entries.get(0).drop));
            assertEquals("Sticker drop", entries.get(0).drop.getTitle());
        });

        factory.inSession(s -> {
            // when
            NotificationSetting setting = s.createQuery("select n from NotificationSetting n left join n.user u where u.id = ?1",
                    NotificationSetting.class).setParameter(1, alice.id).getSingleResult();

            // then
            assertFalse(Hibernate.isInitialized(setting.user));
            assertEquals("alice@zest.io", setting.user.getEmail());
            assertFalse(setting.dropEnabled);
        });
    }

    @Test
    @DisplayName("PESSIMISTIC_WRITE makes a second locker wait and then read the committed balance")
    void pessimisticWrite() throws Exception {
        // given
        openSeeded();
        String lockWallet = "select pw from PointWallet pw where pw.user.id = :userId";
        CountDownLatch secondStarted = new CountDownLatch(1);
        CompletableFuture<Long> second;

        // when
        try (Session s = factory.openSession()) {
            s.beginTransaction();
            PointWallet held = s.createQuery(lockWallet, PointWallet.class).setParameter("userId", alice.id)
                    .setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
            second = CompletableFuture.supplyAsync(() -> factory.fromTransaction(other -> {
                secondStarted.countDown();
                return other.createQuery(lockWallet, PointWallet.class).setParameter("userId", alice.id)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult().balance;
            }));
            assertTrue(secondStarted.await(10, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(500, TimeUnit.MILLISECONDS));
            held.balance -= 20_000L;
            s.getTransaction().commit();
        }

        // then
        assertEquals(30_000L, second.get(10, TimeUnit.SECONDS));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.endsWith("for update")), String.join("\n", executedSql));
        factory.inTransaction(s -> {
            Auction byFind = s.find(Auction.class, camera.id, LockModeType.PESSIMISTIC_WRITE);
            Drop byQuery = s.createQuery("select e from Drop e where e.status = :status", Drop.class)
                    .setParameter("status", DropStatus.OPEN).setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
            s.refresh(byFind, LockModeType.PESSIMISTIC_WRITE);
            assertEquals("Vintage Camera", byFind.title);
            assertEquals(LockModeType.PESSIMISTIC_WRITE, s.getLockMode(byQuery));
        });
    }

    @Test
    @DisplayName("min, max, coalesce, sum and count return the entity types, also over no rows")
    void aggregates() {
        // given
        openSeeded();

        factory.inSession(s -> {
            // when
            Integer bidderNumber = s.createQuery("select min(b.bidderNumber) from Bid b "
                            + "where b.auction.id = :auctionId and b.bidder.id = :bidderId", Integer.class)
                    .setParameter("auctionId", camera.id).setParameter("bidderId", bob.id).getSingleResult();
            Integer noNumber = s.createQuery("select min(b.bidderNumber) from Bid b "
                            + "where b.auction.id = :auctionId and b.bidder.id = :bidderId", Integer.class)
                    .setParameter("auctionId", bag.id).setParameter("bidderId", bob.id).getSingleResult();
            String maxNumber = "select coalesce(max(b.bidderNumber), 0) from Bid b where b.auction.id = :auctionId";
            Integer max = s.createQuery(maxNumber, Integer.class).setParameter("auctionId", camera.id).getSingleResult();
            Integer maxOfNone = s.createQuery(maxNumber, Integer.class).setParameter("auctionId", bag.id).getSingleResult();
            List<PointTransactionType> earning =
                    List.of(PointTransactionType.AUCTION_SETTLE, PointTransactionType.DEPOSIT_FORFEIT_SETTLE);
            Object[] earnings = s.createQuery("select sum(pointHistory.amount), count(pointHistory) from PointHistory pointHistory "
                            + "where pointHistory.user.id = ?1 and pointHistory.type in ?2", Object[].class)
                    .setParameter(1, alice.id).setParameter(2, earning).getSingleResult();
            Long monthSum = s.createQuery("select sum(pointHistory.amount) from PointHistory pointHistory "
                            + "where pointHistory.user.id = ?1 and pointHistory.type in ?2 "
                            + "and pointHistory.createdAt >= ?3 and pointHistory.createdAt < ?4", Long.class)
                    .setParameter(1, alice.id).setParameter(2, earning)
                    .setParameter(3, NOW.withDayOfMonth(1).minusDays(1)).setParameter(4, NOW.plusMonths(1)).getSingleResult();
            Long noSum = s.createQuery("select sum(r.amount) from PlatformRevenue r where r.seller.id = ?1", Long.class)
                    .setParameter(1, bob.id).getSingleResult();
            Long unread = s.createQuery("select count(n) from Notification n where n.user.id = ?1 and n.isRead = false", Long.class)
                    .setParameter(1, alice.id).getSingleResult();

            // then
            assertEquals(2, bidderNumber);
            assertNull(noNumber);
            assertEquals(2, max);
            assertEquals(0, maxOfNone);
            assertEquals(List.of(10_000L, 2L), Arrays.asList(earnings));
            assertEquals(7_000L, monthSum);
            assertNull(noSum);
            assertEquals(2L, unread);
        });
    }

    @Test
    @DisplayName("group by an enum or a code column sums each group, ordered by the sum")
    void groupBy() {
        // given
        openSeeded();

        factory.inSession(s -> {
            // when
            List<Object[]> byType = s.createQuery("select r.revenueType, sum(r.amount), count(r) from PlatformRevenue r "
                            + "where r.occurredAt >= ?1 and r.occurredAt < ?2 group by r.revenueType", Object[].class)
                    .setParameter(1, NOW.minusDays(30)).setParameter(2, NOW).getResultList();
            List<Object[]> byCategory = s.createQuery("select r.categoryCode, sum(r.amount), count(r) from PlatformRevenue r "
                            + "where r.occurredAt >= ?1 and r.occurredAt < ?2 group by r.categoryCode order by sum(r.amount) desc",
                    Object[].class).setParameter(1, NOW.minusDays(30)).setParameter(2, NOW).getResultList();

            // then
            assertEquals(List.of(List.of(PlatformRevenueType.TRADE_COMMISSION, 1_500L, 2L),
                            List.of(PlatformRevenueType.CANCEL_PENALTY, 2_000L, 1L)),
                    byType.stream().map(Arrays::asList).sorted((a, b) -> ((Enum<?>) a.get(0)).ordinal()
                            - ((Enum<?>) b.get(0)).ordinal()).toList());
            assertEquals(List.of(List.of("WATCH", 2_500L, 2L), List.of("CAMERA", 1_000L, 1L)),
                    byCategory.stream().map(Arrays::asList).toList());
        });
    }

    /** Reads the rows like zest does, where a value that is not a Number would silently count as 0. */
    private static List<String> series(NativeQuery<?> query) {
        List<String> out = new ArrayList<>();
        for (Object found : query.getResultList()) {
            Object[] row = (Object[]) found;
            StringBuilder line = new StringBuilder(String.valueOf(row[0]));
            for (Object value : Arrays.asList(row).subList(1, row.length)) {
                line.append(':').append(assertInstanceOf(Number.class, value).longValue());
            }
            out.add(line.toString());
        }
        return out;
    }

    @Test
    @DisplayName("Both native revenue queries of zest run unchanged for every period, with either UUID mapping")
    void nativeRevenueQueries() {
        // given
        openSeeded();
        LocalDateTime from = LocalDateTime.of(2025, 1, 1, 0, 0);
        LocalDateTime to = LocalDateTime.of(2027, 1, 1, 0, 0);
        factory.inTransaction(s -> {
            persist(s, history(alice, PointTransactionType.AUCTION_SETTLE, 1_000L), LocalDateTime.of(2026, 10, 1, 0, 0));
            persist(s, history(alice, PointTransactionType.AUCTION_SETTLE, 5L), LocalDateTime.of(2025, 12, 31, 23, 59, 59));
            persist(s, history(alice, PointTransactionType.AUCTION_SETTLE, 9_000L), to);
        });

        try (SessionFactory varcharKeys = open(openedUrls.get(0) + ";mode=h2", TestDb.license(), "validate", UUID_AS_VARCHAR)) {
            for (SessionFactory each : List.of(factory, varcharKeys)) {
                Map<String, List<String>> earnings = new HashMap<>();
                Map<String, List<String>> revenue = new HashMap<>();

                // when
                each.inSession(s -> {
                    for (Period period : ZestRevenueSql.PERIODS) {
                        earnings.put(period.unit(), series(s.createNativeQuery(ZestRevenueSql.myEarnings(period))
                                .setParameter("userId", alice.id).setParameter("fromDt", from).setParameter("toDt", to)));
                        revenue.put(period.unit(), series(s.createNativeQuery(ZestRevenueSql.adminRevenue(period))
                                .setParameter("fromDt", from).setParameter("toDt", to)));
                    }
                });

                // then
                assertEquals(Map.of(
                        "day", List.of("2025-12-31:5:1", "2026-10-01:1000:1", "2026-10-22:3000:1", "2026-12-01:7000:1"),
                        "month", List.of("2025-12:5:1", "2026-10:4000:2", "2026-12:7000:1"),
                        "quarter", List.of("2025-Q4:5:1", "2026-Q4:11000:3"),
                        "year", List.of("2025:5:1", "2026:11000:3")), earnings);
                assertEquals(Map.of(
                        "day", List.of("2026-10-02:0:9999:1", "2026-11-30:1000:0:1", "2026-12-01:500:2000:2"),
                        "month", List.of("2026-10:0:9999:1", "2026-11:1000:0:1", "2026-12:500:2000:2"),
                        "quarter", List.of("2026-Q4:1500:11999:4"),
                        "year", List.of("2026:1500:11999:4")), revenue);
            }
        }
    }

    @Test
    @DisplayName("Keyword search, in lists, sorting and paging return the same rows as the zest queries expect")
    void searchAndPaging() {
        // given
        openSeeded();

        factory.inSession(s -> {
            // when
            String users = "select user from User user where lower(user.email) like ?1 escape '!' "
                    + "or lower(user.nickname) like ?1 escape '!' order by user.createdAt desc";
            List<User> literalPercent = s.createQuery(users, User.class).setParameter(1, "%100!%!_%").getResultList();
            List<User> literalUnderscore = s.createQuery(users, User.class).setParameter(1, "%seller!_1%").getResultList();
            List<User> wrongUnderscore = s.createQuery(users, User.class).setParameter(1, "%alice!_zest%").getResultList();
            String auctions = "select auction from Auction auction inner join fetch auction.seller as user "
                    + "where auction.categoryCode = ?1 and (lower(auction.title) like ?2 escape '!' "
                    + "or lower(auction.description) like ?2 escape '!') order by auction.createdAt desc";
            List<Auction> pageOne = s.createQuery(auctions, Auction.class).setParameter(1, "CAMERA").setParameter(2, "%camera%")
                    .setFirstResult(0).setMaxResults(1).getResultList();
            List<Auction> pageTwo = s.createQuery(auctions, Auction.class).setParameter(1, "CAMERA").setParameter(2, "%camera%")
                    .setFirstResult(1).setMaxResults(1).getResultList();
            List<UUID> dueClose = s.createQuery("select a.id from Auction a where a.status = :status and a.endAt <= :now "
                            + "order by a.endAt asc", UUID.class)
                    .setParameter("status", AuctionStatus.OPEN).setParameter("now", NOW).setMaxResults(100).getResultList();
            List<UUID> duePay = s.createQuery("select a.id from Auction a where a.status = :status and a.payDeadlineAt is not null "
                            + "and a.payDeadlineAt <= :now order by a.payDeadlineAt asc", UUID.class)
                    .setParameter("status", AuctionStatus.WON).setParameter("now", NOW).setMaxResults(100).getResultList();
            List<Object[]> balances = s.createQuery("select w.user.id, w.balance from PointWallet w where w.user.id in ?1 "
                    + "order by w.balance", Object[].class).setParameter(1, List.of(alice.id, bob.id, seller.id)).getResultList();
            List<String> faqs = s.createQuery("select faq.question from Faq faq where faq.isVisible = ?1 "
                    + "order by faq.sortOrder asc, faq.createdAt asc", String.class).setParameter(1, true).getResultList();
            List<String> notices = s.createQuery("select notice.title from Notice notice "
                    + "order by notice.isPinned desc, notice.createdAt desc", String.class).getResultList();
            List<UUID> exists = s.createQuery("select u.id from User u where u.email = ?1", UUID.class)
                    .setParameter(1, "bob@zest.io").setMaxResults(1).getResultList();
            List<User> noIds = s.createQuery("select u from User u where u.id in ?1", User.class)
                    .setParameter(1, List.of()).getResultList();

            // then
            assertEquals(List.of(alice.id), literalPercent.stream().map(u -> u.id).toList());
            assertEquals(List.of(seller.id), literalUnderscore.stream().map(u -> u.id).toList());
            assertEquals(List.of(), wrongUnderscore);
            assertEquals(List.of(bag.id), pageOne.stream().map(a -> a.id).toList());
            assertEquals(List.of(camera.id), pageTwo.stream().map(a -> a.id).toList());
            assertEquals(List.of(camera.id), dueClose);
            assertEquals(List.of(watch.id), duePay);
            assertEquals(List.of(List.of(bob.id, 30_000L), List.of(alice.id, 50_000L)),
                    balances.stream().map(Arrays::asList).toList());
            assertEquals(List.of("How to bid?", "How to ship?"), faqs);
            assertEquals(List.of("pinned", "recent"), notices);
            assertEquals(List.of(bob.id), exists);
            assertEquals(List.of(), noIds);
        });
    }

    @Test
    @DisplayName("Bulk update and delete report the affected rows and leave the others alone")
    void bulkUpdateAndDelete() {
        // given
        openSeeded();

        // when
        int marked = factory.fromTransaction(s -> s.createMutationQuery("update Notification notification "
                        + "set notification.isRead = ?1, notification.readAt = ?2 "
                        + "where notification.user.id = ?3 and notification.isRead = ?4")
                .setParameter(1, true).setParameter(2, NOW).setParameter(3, alice.id).setParameter(4, false).executeUpdate());
        int viewed = factory.fromTransaction(s -> s.createMutationQuery("update Notice notice "
                + "set notice.viewCount = notice.viewCount + ?1 where notice.title = ?2")
                .setParameter(1, 1L).setParameter(2, "recent").executeUpdate());
        int deleted = factory.fromTransaction(s -> s.createMutationQuery("delete from Bid b where b.bidder.id = ?1")
                .setParameter(1, alice.id).executeUpdate());
        factory.inTransaction(s -> s.createQuery("select r from InquiryDropRequest r left join r.inquiry i where i.title = ?1",
                InquiryDropRequest.class).setParameter(1, "with request").getResultList().forEach(s::remove));

        // then
        assertEquals(2, marked);
        assertEquals(1, viewed);
        assertEquals(2, deleted);
        factory.inSession(s -> {
            assertEquals(List.of("other"), s.createQuery("select n.title from Notification n where n.isRead = false", String.class)
                    .getResultList());
            assertEquals(List.of(0L, 1L), s.createQuery("select n.viewCount from Notice n order by n.viewCount", Long.class)
                    .getResultList());
            assertEquals(1L, s.createQuery("select count(b) from Bid b", Long.class).getSingleResult());
            assertEquals(0L, s.createQuery("select count(r) from InquiryDropRequest r", Long.class).getSingleResult());
        });
    }

    @Test
    @DisplayName("Duplicate keys surface as a ConstraintViolationException with SQLState 23505 and roll back")
    void uniqueViolation() {
        // given
        openSeeded();

        // when
        ConstraintViolationException email = assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> s.persist(user("bob@zest.io", "copy"))));
        ConstraintViolationException wallet = assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> {
                    s.persist(wallet(s.getReference(User.class, bob.id), 1L));
                    s.flush();
                }));
        ConstraintViolationException entry = assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> s.persist(dropEntry(
                        s.createQuery("select d from Drop d", Drop.class).getSingleResult(), s.getReference(User.class, bob.id)))));
        ConstraintViolationException referenced = assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> s.createMutationQuery("delete from User u where u.id = ?1")
                        .setParameter(1, bob.id).executeUpdate()));

        // then
        assertEquals("23505", email.getSQLState());
        assertEquals("23505", wallet.getSQLState());
        assertEquals("23505", entry.getSQLState());
        assertEquals("23503", referenced.getSQLState());
        assertEquals(3L, factory.<Long>fromSession(s -> s.createQuery("select count(u) from User u", Long.class).getSingleResult()));
    }

    @Test
    @DisplayName("The same core path works over tcp:// with the schema created and validated remotely")
    void remoteCorePath() throws SQLException {
        // given
        String url = TestDb.uniqueMemUrl();
        openedUrls.add(url);
        try (Connection server = TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests")) {
            assertTrue(server.isValid(5));
        }
        String remoteUrl = "jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + url.substring(url.lastIndexOf(':') + 1)
                + ";mode=h2";
        factory = open(remoteUrl, "secret-for-tests", "create");
        open(remoteUrl, "secret-for-tests", "validate", UUID_AS_VARCHAR).close();
        factory.inTransaction(this::seed);

        // when
        factory.inTransaction(s -> {
            PointWallet held = s.createQuery("select pw from PointWallet pw where pw.user.id = :userId", PointWallet.class)
                    .setParameter("userId", alice.id).setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
            held.balance -= 12_000L;
        });
        ConstraintViolationException duplicate = assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> s.persist(user("bob@zest.io", "copy"))));

        // then
        assertEquals("23505", duplicate.getSQLState());
        factory.inSession(s -> {
            List<Auction> page = s.createQuery("select auction from Auction auction inner join fetch auction.seller as user "
                            + "where lower(auction.title) like ?1 escape '!' order by auction.createdAt desc", Auction.class)
                    .setParameter(1, "%camera%").setFirstResult(1).setMaxResults(1).getResultList();
            assertEquals(List.of(camera.id), page.stream().map(a -> a.id).toList());
            assertEquals(LONG_TEXT, page.get(0).description);
            assertEquals(NOW.minusDays(2), page.get(0).startAt);
            assertEquals(38_000L, s.createQuery("select sum(w.balance) from PointWallet w where w.user.id in ?1", Long.class)
                    .setParameter(1, List.of(alice.id)).getSingleResult());
        });
    }
}
