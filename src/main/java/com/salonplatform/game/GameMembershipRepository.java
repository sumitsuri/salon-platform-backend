package com.salonplatform.game;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface GameMembershipRepository extends JpaRepository<GameMembership, UUID> {

    List<GameMembership> findByBranchIdOrderByJoinedOn(UUID branchId);

    List<GameMembership> findByStaffIdOrderByJoinedOn(UUID staffId);
}
