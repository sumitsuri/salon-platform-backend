package com.salonplatform.game;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.UUID;

/** Staff see a lesson only after the brand owner has read and approved it. */
@Entity
@Table(name = "game_lesson_approvals", uniqueConstraints = @UniqueConstraint(columnNames = {"tenant_id", "lesson_key"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GameLessonApproval {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "tenant_id", nullable = false)
    private UUID tenantId;

    @Column(name = "lesson_key", nullable = false, length = 40)
    private String lessonKey;

    @Column(nullable = false)
    private UUID approvedByUserId;

    @CreationTimestamp
    private Instant approvedAt;
}
