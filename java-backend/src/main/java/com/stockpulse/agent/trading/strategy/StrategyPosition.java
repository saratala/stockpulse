package com.stockpulse.agent.trading.strategy;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One strategy's holding in one ticker. Alpaca nets positions per symbol across the account, so each
 * strategy's own book (quantity, cost, stop, P&L) lives here; orders carry the strategy in their
 * client_order_id.
 */
@Entity
@Table(name = "strategy_positions")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StrategyPosition {

    public enum Status { PENDING_ENTRY, OPEN, PENDING_EXIT, CLOSED, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private StrategyRules.Strategy strategy;

    @Column(nullable = false, length = 10)
    private String ticker;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(precision = 18, scale = 9)
    private BigDecimal qty;

    @Column(name = "entry_price", precision = 14, scale = 4)
    private BigDecimal entryPrice;

    /** Requested notional while pending; qty x fill price once filled. */
    @Column(name = "entry_notional", precision = 14, scale = 2)
    private BigDecimal entryNotional;

    @Column(name = "stop_price", precision = 14, scale = 4)
    private BigDecimal stopPrice;

    @Column(name = "entry_order_id", length = 64)
    private String entryOrderId;

    @Column(name = "entry_at")
    private LocalDateTime entryAt;

    /** New York trading date of the entry; swing exits count sessions from here. */
    @Column(name = "entry_date")
    private LocalDate entryDate;

    @Column(name = "exit_order_id", length = 64)
    private String exitOrderId;

    @Column(name = "exit_price", precision = 14, scale = 4)
    private BigDecimal exitPrice;

    @Column(name = "exit_at")
    private LocalDateTime exitAt;

    @Column(name = "exit_reason", length = 32)
    private String exitReason;

    @Column(name = "realized_pnl", precision = 14, scale = 2)
    private BigDecimal realizedPnl;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        createdAt = updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public boolean isLive() {
        return status == Status.PENDING_ENTRY || status == Status.OPEN || status == Status.PENDING_EXIT;
    }
}
