package com.salonplatform.game;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** One branch's game: off unless a row exists and is enabled. Rewards count from seasonStart to endedOn. */
@Entity
@Table(name = "game_branches")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GameBranch {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID tenantId;

    @Column(nullable = false, unique = true)
    private UUID branchId;

    @Column(nullable = false)
    private boolean enabled;

    @Column(nullable = false)
    private LocalDate seasonStart;

    /** Last day that earns rewards; null while running. */
    private LocalDate endedOn;

    /** Most this branch can earn in rewards in one calendar month. */
    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal monthlyLimit;
}
