package com.salonplatform.game;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GameBranchRepository extends JpaRepository<GameBranch, UUID> {

    Optional<GameBranch> findByBranchId(UUID branchId);

    /** Locks the row so two people can't pay the same balance at once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from GameBranch g where g.branchId = :branchId")
    Optional<GameBranch> lockByBranchId(UUID branchId);

    List<GameBranch> findByTenantId(UUID tenantId);
}
