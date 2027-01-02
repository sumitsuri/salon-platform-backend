package com.salonplatform.game;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** Reward amounts from a date onwards. Changes add a row, so rewards already earned keep their value. */
@Entity
@Table(name = "game_rates", uniqueConstraints = @UniqueConstraint(columnNames = {"branch_id", "effective_from"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GameRate {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID tenantId;

    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal spotAmount;

    @Column(nullable = false)
    private int weeklyGoal;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal giftAmount;

    @Column(nullable = false)
    private int salonGoal;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal treatAmount;
}
