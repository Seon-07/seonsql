package com.seon.seonsql.hibernate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.OneToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.LocalDateTime;
import java.util.UUID;

/** The 14 entities of the zest domain module, reduced to their mappings. */
final class ZestModel {
    static final Class<?>[] ENTITIES = {
            User.class, Auction.class, Bid.class, Notification.class, NotificationSetting.class, PlatformRevenue.class,
            PointWallet.class, PointHistory.class, Drop.class, DropEntry.class, Inquiry.class, InquiryDropRequest.class,
            Faq.class, Notice.class
    };

    private ZestModel() {
    }

    enum UserStatus { ACTIVE, INACTIVE, BLOCKED, DELETED }

    enum UserRole { USER, ADMIN }

    enum AuctionDuration { HOURS_24, HOURS_48 }

    enum AuctionStatus {
        READY, OPEN, CANCELED, UNSOLD, WON, WON_CANCELED, TRADING, TRADE_CANCELED, SHIPPED, ON_HOLD, COMPLETED
    }

    enum NotificationCategory { AUCTION, DROP, INQUIRY }

    enum NotificationType { AUCTION_OUTBID, AUCTION_WON, DROP_WON, INQUIRY_ANSWERED }

    enum PlatformRevenueType { TRADE_COMMISSION, CANCEL_PENALTY }

    enum PointTransactionType { BID_DEPOSIT_HOLD, BID_DEPOSIT_REFUND, AUCTION_SETTLE, DEPOSIT_FORFEIT_SETTLE }

    enum PointRefType { AUCTION }

    enum DropType { FIRST_COME, RAFFLE }

    enum DropStatus { READY, OPEN, CLOSED, CANCELED }

    enum DropEntryStatus { APPLIED, WIN, LOSE }

    enum InquiryStatus { WAITING, ANSWERED }

    /** A guess at com.seon.core BaseEntity, whose source is not available here. */
    @MappedSuperclass
    abstract static class BaseEntity {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        UUID id;

        @Column(name = "created_at", nullable = false, updatable = false)
        LocalDateTime createdAt;

        @Column(name = "updated_at", nullable = false)
        LocalDateTime updatedAt;

        @Column(name = "created_by", length = 100, updatable = false)
        String createdBy;

        @Column(name = "updated_by", length = 100)
        String updatedBy;

        @Column(name = "is_deleted", nullable = false)
        boolean isDeleted;

        @PrePersist
        void onPersist() {
            if (createdAt == null) {
                createdAt = LocalDateTime.now();
            }
            updatedAt = createdAt;
        }

        @PreUpdate
        void onUpdate() {
            updatedAt = LocalDateTime.now();
        }
    }

    @Entity(name = "User")
    @Table(name = "users")
    static class User extends BaseEntity {
        @Column(unique = true, nullable = false)
        String email;

        @Column(nullable = false)
        String password;

        @Column(nullable = false)
        String nickname;

        @Enumerated(EnumType.STRING)
        @Column(nullable = false)
        UserStatus status;

        @Enumerated(EnumType.STRING)
        @Column(nullable = false)
        UserRole role;

        @Column(name = "recipient_name", length = 50)
        String recipientName;

        @Column(name = "recipient_phone", length = 30)
        String recipientPhone;

        @Column(name = "shipping_address", length = 300)
        String shippingAddress;

        String getEmail() {
            return email;
        }
    }

    @Entity(name = "Auction")
    @Table(name = "auctions", indexes = {
            @Index(name = "idx_auctions_status_start_at", columnList = "status, start_at"),
            @Index(name = "idx_auctions_status_end_at", columnList = "status, end_at"),
            @Index(name = "idx_auctions_status_pay_deadline_at", columnList = "status, pay_deadline_at"),
            @Index(name = "idx_auctions_status_ship_deadline_at", columnList = "status, ship_deadline_at"),
            @Index(name = "idx_auctions_status_confirm_deadline_at", columnList = "status, confirm_deadline_at")
    })
    static class Auction extends BaseEntity {
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "seller_id", nullable = false)
        User seller;

        @Column(length = 100, nullable = false)
        String title;

        @Column(nullable = false, columnDefinition = "TEXT")
        String description;

        @Column(name = "category_code", length = 20, nullable = false)
        String categoryCode;

        @Column(name = "start_price", nullable = false)
        Long startPrice;

        @Column(name = "current_price", nullable = false)
        Long currentPrice;

        @Column(name = "highest_bidder_id")
        UUID highestBidderId;

        @Enumerated(EnumType.STRING)
        @Column(length = 20, nullable = false)
        AuctionDuration duration;

        @Column(name = "start_at", nullable = false)
        LocalDateTime startAt;

        @Column(name = "end_at", nullable = false)
        LocalDateTime endAt;

        @Enumerated(EnumType.STRING)
        @Column(length = 30, nullable = false)
        AuctionStatus status;

        @Column(name = "pay_deadline_at")
        LocalDateTime payDeadlineAt;

        @Column(name = "ship_deadline_at")
        LocalDateTime shipDeadlineAt;

        @Column(name = "confirm_deadline_at")
        LocalDateTime confirmDeadlineAt;

        @Column(name = "hold_reason", length = 500)
        String holdReason;

        String getTitle() {
            return title;
        }
    }

    @Entity(name = "Bid")
    @Table(name = "bids", indexes = {
            @Index(name = "idx_bids_auction_created", columnList = "auction_id, created_at"),
            @Index(name = "idx_bids_auction_bidder", columnList = "auction_id, bidder_id"),
            @Index(name = "idx_bids_bidder_created", columnList = "bidder_id, created_at")
    })
    static class Bid extends BaseEntity {
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "auction_id", nullable = false)
        Auction auction;

        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "bidder_id", nullable = false)
        User bidder;

        @Column(name = "bid_amount", nullable = false)
        Long bidAmount;

        @Column(name = "bidder_number", nullable = false)
        Integer bidderNumber;
    }

    @Entity(name = "Notification")
    @Table(name = "notifications", indexes = {
            @Index(name = "idx_notifications_user_created", columnList = "user_id, created_at DESC"),
            @Index(name = "idx_notifications_user_read", columnList = "user_id, is_read")
    })
    static class Notification extends BaseEntity {
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "user_id", nullable = false)
        User user;

        @Enumerated(EnumType.STRING)
        @Column(length = 30, nullable = false)
        NotificationCategory category;

        @Enumerated(EnumType.STRING)
        @Column(length = 40, nullable = false)
        NotificationType type;

        @Column(length = 100, nullable = false)
        String title;

        @Column(length = 300, nullable = false)
        String message;

        @Column(name = "target_path", length = 255)
        String targetPath;

        @Column(name = "is_read", nullable = false)
        Boolean isRead;

        @Column(name = "read_at")
        LocalDateTime readAt;
    }

    @Entity(name = "NotificationSetting")
    @Table(name = "notification_settings")
    static class NotificationSetting extends BaseEntity {
        @OneToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "user_id", nullable = false, unique = true)
        User user;

        @Column(name = "auction_enabled", nullable = false)
        Boolean auctionEnabled;

        @Column(name = "drop_enabled", nullable = false)
        Boolean dropEnabled;

        @Column(name = "inquiry_enabled", nullable = false)
        Boolean inquiryEnabled;
    }

    @Entity(name = "PlatformRevenue")
    @Table(name = "platform_revenues", indexes = {
            @Index(name = "idx_platform_revenues_occurred_type", columnList = "occurred_at, revenue_type"),
            @Index(name = "idx_platform_revenues_seller_occurred", columnList = "seller_id, occurred_at"),
            @Index(name = "idx_platform_revenues_ref", columnList = "ref_type, ref_id")
    })
    static class PlatformRevenue extends BaseEntity {
        @Enumerated(EnumType.STRING)
        @Column(name = "revenue_type", length = 30, nullable = false)
        PlatformRevenueType revenueType;

        @Column(nullable = false)
        Long amount;

        @Column(name = "fee_rate", nullable = false)
        Integer feeRate;

        @Enumerated(EnumType.STRING)
        @Column(length = 20, nullable = false)
        AuctionDuration duration;

        @Column(name = "category_code", length = 20, nullable = false)
        String categoryCode;

        @Enumerated(EnumType.STRING)
        @Column(name = "ref_type", length = 20, nullable = false)
        PointRefType refType;

        @Column(name = "ref_id", nullable = false)
        UUID refId;

        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "seller_id", nullable = false)
        User seller;

        @Column(name = "occurred_at", nullable = false)
        LocalDateTime occurredAt;

        @Column(length = 200, nullable = false)
        String description;
    }

    @Entity(name = "PointWallet")
    @Table(name = "point_wallets")
    static class PointWallet extends BaseEntity {
        @OneToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "user_id", nullable = false, unique = true)
        User user;

        @Column(nullable = false)
        Long balance;
    }

    @Entity(name = "PointHistory")
    @Table(name = "point_histories", indexes = {
            @Index(name = "idx_point_histories_user_created", columnList = "user_id, created_at"),
            @Index(name = "idx_point_histories_ref", columnList = "ref_type, ref_id")
    })
    static class PointHistory extends BaseEntity {
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "user_id", nullable = false)
        User user;

        @Enumerated(EnumType.STRING)
        @Column(length = 40, nullable = false)
        PointTransactionType type;

        @Column(nullable = false)
        Long amount;

        @Column(name = "balance_after", nullable = false)
        Long balanceAfter;

        @Enumerated(EnumType.STRING)
        @Column(name = "ref_type", length = 20, nullable = false)
        PointRefType refType;

        @Column(name = "ref_id")
        UUID refId;

        @Column(length = 200, nullable = false)
        String description;
    }

    @Entity(name = "Drop")
    @Table(name = "drops", indexes = {
            @Index(name = "idx_drops_status_start_at", columnList = "status, start_at"),
            @Index(name = "idx_drops_status_end_at", columnList = "status, end_at")
    })
    static class Drop extends BaseEntity {
        @Column(length = 100, nullable = false)
        String title;

        @Column(length = 2000, nullable = false)
        String description;

        @Enumerated(EnumType.STRING)
        @Column(name = "drop_type", length = 20, nullable = false)
        DropType dropType;

        @Column(name = "total_quantity", nullable = false)
        int totalQuantity;

        @Column(name = "remaining_quantity", nullable = false)
        int remainingQuantity;

        @Enumerated(EnumType.STRING)
        @Column(length = 20, nullable = false)
        DropStatus status;

        @Column(name = "start_at", nullable = false)
        LocalDateTime startAt;

        @Column(name = "end_at", nullable = false)
        LocalDateTime endAt;

        @Column(name = "applicant_count", nullable = false)
        long applicantCount;

        String getTitle() {
            return title;
        }
    }

    @Entity(name = "DropEntry")
    @Table(name = "drop_entries",
            uniqueConstraints = @UniqueConstraint(name = "uk_drop_entries_drop_user", columnNames = {"drop_id", "user_id"}),
            indexes = {
                    @Index(name = "idx_drop_entries_user_created", columnList = "user_id, created_at DESC"),
                    @Index(name = "idx_drop_entries_drop_status", columnList = "drop_id, status")
            })
    static class DropEntry extends BaseEntity {
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "drop_id", nullable = false)
        Drop drop;

        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "user_id", nullable = false)
        User user;

        @Enumerated(EnumType.STRING)
        @Column(length = 20, nullable = false)
        DropEntryStatus status;

        @Column(length = 200)
        String message;
    }

    @Entity(name = "Inquiry")
    @Table(name = "inquiries", indexes = {
            @Index(name = "idx_inquiries_user_created", columnList = "user_id, created_at DESC"),
            @Index(name = "idx_inquiries_status_created", columnList = "status, created_at DESC")
    })
    static class Inquiry extends BaseEntity {
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "user_id", nullable = false)
        User user;

        @Column(name = "category_code", length = 50, nullable = false)
        String categoryCode;

        @Column(length = 100, nullable = false)
        String title;

        @Column(length = 2000, nullable = false)
        String content;

        @Enumerated(EnumType.STRING)
        @Column(length = 20, nullable = false)
        InquiryStatus status;

        @Column(name = "answered_at")
        LocalDateTime answeredAt;
    }

    @Entity(name = "InquiryDropRequest")
    @Table(name = "inquiry_drop_requests")
    static class InquiryDropRequest extends BaseEntity {
        @OneToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "inquiry_id", nullable = false, unique = true)
        Inquiry inquiry;

        @Enumerated(EnumType.STRING)
        @Column(name = "drop_type", length = 20, nullable = false)
        DropType dropType;

        @Column(name = "total_quantity", nullable = false)
        Integer totalQuantity;

        @Column(name = "fee_amount", nullable = false)
        Long feeAmount;

        @Column(length = 1000)
        String note;

        @Column(name = "created_drop_id")
        UUID createdDropId;
    }

    @Entity(name = "Faq")
    @Table(name = "faqs")
    static class Faq extends BaseEntity {
        @Column(length = 100, nullable = false)
        String question;

        @Column(length = 500, nullable = false)
        String answer;

        @Column(name = "is_visible", nullable = false)
        Boolean isVisible;

        @Column(name = "sort_order", nullable = false)
        Integer sortOrder;

        @Column(length = 20, nullable = false)
        String categoryCode;
    }

    @Entity(name = "Notice")
    @Table(name = "notices")
    static class Notice extends BaseEntity {
        @Column(length = 50, nullable = false)
        String title;

        @Column(nullable = false, columnDefinition = "TEXT")
        String content;

        @Column(name = "is_pinned", nullable = false)
        Boolean isPinned;

        @Column(name = "view_count", nullable = false)
        long viewCount;
    }
}
