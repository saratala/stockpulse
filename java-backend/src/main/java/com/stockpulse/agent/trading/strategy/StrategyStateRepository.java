package com.stockpulse.agent.trading.strategy;

import org.springframework.data.jpa.repository.JpaRepository;

public interface StrategyStateRepository extends JpaRepository<StrategyState, StrategyRules.Strategy> {
}
