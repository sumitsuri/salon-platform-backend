package com.salonplatform.game;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "game_lesson_passes", uniqueConstraints = @UniqueConstraint(columnNames = {"staff_id", "lesson_key"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GameLessonPass {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID tenantId;

    @Column(name = "staff_id", nullable = false)
    private UUID staffId;

    @Column(name = "lesson_key", nullable = false, length = 40)
    private String lessonKey;

    @Column(nullable = false)
    private LocalDate passedOn;
}
