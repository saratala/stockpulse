package com.stockpulse.agent.trading.strategy;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * A conditional paper trade: when {@code triggerSymbol} crosses {@code triggerPrice}, buy
 * {@code notional} dollars of {@code symbol}; afterwards exit when the trigger symbol reaches the
 * stop or the target. Levels live on the trigger symbol so a plan can be "if SNDK breaks 98.40,
 * buy SNDU; stop if SNDK falls to 88, take profit at 106", including inverse funds (target below
 * stop). Plans in the same OCO group cancel each other once one triggers.
 */
@Entity
@Table(name = "trade_plans")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TradePlan {

    public enum Trigger { NOW, ABOVE, BELOW }

    public enum Status { WAITING, ACTIVE, DONE, CANCELLED, EXPIRED, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private StrategyRules.Strategy strategy;

    /** What to buy. */
    @Column(nullable = false, length = 10)
    private String symbol;

    /** What to watch (defaults to {@code symbol}). */
    @Column(name = "trigger_symbol", nullable = false, length = 10)
    private String triggerSymbol;

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_type", nullable = false, length = 8)
    private Trigger triggerType;

    @Column(name = "trigger_price", precision = 14, scale = 4)
    private BigDecimal triggerPrice;

    /** Exit level on the trigger symbol. Below the target for a normal long, above it for an inverse trade. */
    @Column(name = "stop_price", nullable = false, precision = 14, scale = 4)
    private BigDecimal stopPrice;

    @Column(name = "target_price", nullable = false, precision = 14, scale = 4)
    private BigDecimal targetPrice;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal notional;

    @Column(name = "oco_group", length = 32)
    private String ocoGroup;

    /** Untriggered plans expire at this time. Open positions are unaffected. */
    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(name = "position_id")
    private Long positionId;

    @Column(columnDefinition = "TEXT")
    private String note;

    @Column(name = "status_reason", columnDefinition = "TEXT")
    private String statusReason;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "triggered_at")
    private LocalDateTime triggeredAt;

    @Column(name = "closed_at")
    private LocalDateTime closedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }

    /** True when gains come from the trigger symbol rising (target above stop). */
    public boolean bullishOnTrigger() {
        return targetPrice.compareTo(stopPrice) > 0;
    }

    public boolean triggered(BigDecimal px) {
        return switch (triggerType) {
            case NOW -> true;
            case ABOVE -> px != null && px.compareTo(triggerPrice) >= 0;
            case BELOW -> px != null && px.compareTo(triggerPrice) <= 0;
        };
    }

    public boolean stopHit(BigDecimal px) {
        return px != null && (bullishOnTrigger() ? px.compareTo(stopPrice) <= 0 : px.compareTo(stopPrice) >= 0);
    }

    public boolean targetHit(BigDecimal px) {
        return px != null && (bullishOnTrigger() ? px.compareTo(targetPrice) >= 0 : px.compareTo(targetPrice) <= 0);
    }
}
