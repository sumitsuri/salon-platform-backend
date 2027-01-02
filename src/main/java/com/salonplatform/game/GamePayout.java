package com.salonplatform.game;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A reward the manager handed over. The matching branch expense keeps the cash record straight. */
@Entity
@Table(name = "game_payouts", indexes = @Index(name = "idx_game_payouts_branch", columnList = "branch_id"))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GamePayout {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID tenantId;

    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    /** Null for a treat shared by the whole salon. */
    private UUID staffId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private GameRewardKind kind;

    @Column(nullable = false)
    private LocalDate seasonStart;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false)
    private UUID givenByUserId;

    @CreationTimestamp
    private Instant givenAt;

    /** When the employee confirmed they received it. */
    private Instant confirmedAt;

    private UUID expenditureId;
}
