package com.stockpulse.agent.trading.strategy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface TradePlanRepository extends JpaRepository<TradePlan, Long> {

    List<TradePlan> findByStatusIn(Collection<TradePlan.Status> statuses);

    List<TradePlan> findAllByOrderByCreatedAtDesc();
}
