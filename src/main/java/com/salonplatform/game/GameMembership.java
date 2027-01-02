package com.salonplatform.game;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.util.UUID;

/** A stretch of days when a person chose to play. Leaving closes it; coming back opens another. */
@Entity
@Table(name = "game_memberships", indexes = @Index(name = "idx_game_memberships_branch", columnList = "branch_id"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GameMembership {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID tenantId;

    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    @Column(nullable = false)
    private UUID staffId;

    @Column(nullable = false)
    private LocalDate joinedOn;

    private LocalDate leftOn;

    /** Service categories this person already sold regularly before joining, one per line. They earn no add-on reward. */
    @Column(columnDefinition = "TEXT")
    private String usualCategories;
}
