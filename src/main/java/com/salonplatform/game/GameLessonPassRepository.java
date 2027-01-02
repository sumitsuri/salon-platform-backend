package com.salonplatform.game;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface GameLessonPassRepository extends JpaRepository<GameLessonPass, UUID> {

    List<GameLessonPass> findByStaffIdIn(Collection<UUID> staffIds);

    boolean existsByStaffIdAndLessonKey(UUID staffId, String lessonKey);
}
