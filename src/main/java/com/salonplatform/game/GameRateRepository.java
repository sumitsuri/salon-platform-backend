package com.salonplatform.game;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface GameRateRepository extends JpaRepository<GameRate, UUID> {

    List<GameRate> findByBranchIdOrderByEffectiveFrom(UUID branchId);
}
