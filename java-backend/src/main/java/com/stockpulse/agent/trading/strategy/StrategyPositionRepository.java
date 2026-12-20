package com.stockpulse.agent.trading.strategy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface StrategyPositionRepository extends JpaRepository<StrategyPosition, Long> {

    List<StrategyPosition> findByStrategyAndStatusIn(StrategyRules.Strategy strategy, Collection<StrategyPosition.Status> statuses);

    List<StrategyPosition> findByStatusIn(Collection<StrategyPosition.Status> statuses);

    List<StrategyPosition> findByStrategy(StrategyRules.Strategy strategy);

    List<StrategyPosition> findByTickerAndStatusIn(String ticker, Collection<StrategyPosition.Status> statuses);
}
