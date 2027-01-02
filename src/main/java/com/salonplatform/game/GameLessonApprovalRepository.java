package com.salonplatform.game;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GameLessonApprovalRepository extends JpaRepository<GameLessonApproval, UUID> {

    List<GameLessonApproval> findByTenantId(UUID tenantId);

    Optional<GameLessonApproval> findByTenantIdAndLessonKey(UUID tenantId, String lessonKey);
}
