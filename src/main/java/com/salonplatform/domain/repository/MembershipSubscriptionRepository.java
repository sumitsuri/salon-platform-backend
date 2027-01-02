package com.salonplatform.domain.repository;

import com.salonplatform.domain.entity.MembershipSubscription;
import com.salonplatform.domain.enums.MembershipStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface MembershipSubscriptionRepository extends JpaRepository<MembershipSubscription, UUID> {
    List<MembershipSubscription> findByTenantIdAndCustomerIdOrderByCreatedAtDesc(UUID tenantId, UUID customerId);

    Optional<MembershipSubscription> findFirstByTenantIdAndCustomerIdAndStatusAndEndsOnGreaterThanEqualOrderByEndsOnDesc(
            UUID tenantId, UUID customerId, MembershipStatus status, LocalDate onOrAfter);

    List<MembershipSubscription> findByTenantIdOrderByCreatedAtDesc(UUID tenantId);

    List<MembershipSubscription> findByTenantIdAndStatusAndEndsOnGreaterThanEqualOrderByEndsOnAsc(
            UUID tenantId, MembershipStatus status, LocalDate onOrAfter);

    List<MembershipSubscription> findByTenantIdAndBranchIdAndStatusAndEndsOnGreaterThanEqualOrderByEndsOnAsc(
            UUID tenantId, UUID branchId, MembershipStatus status, LocalDate onOrAfter);

    List<MembershipSubscription> findByTenantIdAndStatusAndEndsOnBefore(
            UUID tenantId, MembershipStatus status, LocalDate before);

    List<MembershipSubscription> findByTenantIdAndSoldByStaffIdIsNotNull(UUID tenantId);

    /** Customers holding a membership that is active on the given day, for bulk reporting. */
    @Query("SELECT DISTINCT m.customerId FROM MembershipSubscription m "
            + "WHERE m.tenantId = :tenantId AND m.status = :status AND m.endsOn >= :onOrAfter")
    Set<UUID> findCustomerIdsWithMembership(
            @Param("tenantId") UUID tenantId,
            @Param("status") MembershipStatus status,
            @Param("onOrAfter") LocalDate onOrAfter);
}
