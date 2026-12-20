package com.stockpulse.agent.trading.strategy;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** Per-strategy bookkeeping: budget, benchmark at start, and when it last acted. */
@Entity
@Table(name = "strategy_state")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StrategyState {

    @Id
    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private StrategyRules.Strategy strategy;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal budget;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    /** SPY price when the strategy placed its first order: the benchmark's starting point. */
    @Column(name = "spy_start_price", precision = 14, scale = 4)
    private BigDecimal spyStartPrice;

    @Column(name = "last_rebalance_date")
    private LocalDate lastRebalanceDate;

    @Column(name = "last_swing_date")
    private LocalDate lastSwingDate;
}
