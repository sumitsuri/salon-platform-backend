package com.salonplatform.repository;

import com.salonplatform.domain.entity.Booking;
import com.salonplatform.domain.entity.BookingLineItem;
import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.Customer;
import com.salonplatform.domain.entity.Invoice;
import com.salonplatform.domain.entity.Payment;
import com.salonplatform.domain.entity.PaymentSplit;
import com.salonplatform.domain.entity.Staff;
import com.salonplatform.domain.enums.BookingDateBasis;
import com.salonplatform.domain.enums.PaymentMode;
import com.salonplatform.dto.booking.BookingListFilter;
import jakarta.persistence.criteria.AbstractQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.From;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class BookingSpecifications {

    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    private BookingSpecifications() {}

    public static Specification<Booking> fromFilter(UUID tenantId, BookingListFilter filter) {
        Specification<Booking> spec = bookingsOnly(tenantId, filter);
        boolean byPaidDate = filter.getDateBasis() == BookingDateBasis.PAID
                && (filter.getDateFrom() != null || filter.getDateTo() != null);
        if (filter.getPaymentMethod() == null && !byPaidDate) {
            return spec;
        }
        return spec.and((root, query, cb) -> {
            var sq = query.subquery(Long.class);
            var payment = sq.from(Payment.class);
            sq.select(cb.literal(1L));
            sq.where(cb.and(
                    cb.equal(payment.get("bookingId"), root.get("id")),
                    paymentInScope(payment, cb, tenantId, filter),
                    paidBy(payment, sq, cb, filter.getPaymentMethod())));
            return cb.exists(sq);
        });
    }

    /** Every condition on the booking itself; the payment method and payment dates are left to the caller. */
    public static Specification<Booking> bookingsOnly(UUID tenantId, BookingListFilter filter) {
        // Platform super-admin has no tenant on the JWT; omit tenant scope so brand-wide lists work.
        Specification<Booking> spec = (root, query, cb) -> cb.conjunction();
        if (tenantId != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("tenantId"), tenantId));
        }
        spec = spec.and((root, query, cb) -> cb.isNull(root.get("deletedAt")));

        if (filter.getBranchId() != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("branchId"), filter.getBranchId()));
        } else if (filter.getBranchIds() != null && !filter.getBranchIds().isEmpty()) {
            spec = spec.and((root, query, cb) -> root.get("branchId").in(filter.getBranchIds()));
        }
        if (filter.getStatus() != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("status"), filter.getStatus()));
        }
        if (filter.getCustomerId() != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("customerId"), filter.getCustomerId()));
        } else if (filter.getCustomer() != null && !filter.getCustomer().isBlank()) {
            String q = "%" + filter.getCustomer().trim().toLowerCase() + "%";
            String passQ = "%" + filter.getCustomer().trim().toUpperCase() + "%";
            spec = spec.and((root, query, cb) -> {
                var sq = query.subquery(Long.class);
                var customer = sq.from(Customer.class);
                sq.select(cb.literal(1L));
                sq.where(cb.and(
                        cb.equal(customer.get("id"), root.get("customerId")),
                        cb.or(
                                cb.like(cb.lower(customer.get("name")), q),
                                cb.like(customer.get("phone"), "%" + filter.getCustomer().trim() + "%"),
                                cb.like(cb.upper(customer.get("visitPassId")), passQ)
                        )
                ));
                return cb.exists(sq);
            });
        }
        if (filter.getBranch() != null && !filter.getBranch().isBlank()) {
            String q = "%" + filter.getBranch().trim().toLowerCase() + "%";
            spec = spec.and((root, query, cb) -> {
                var sq = query.subquery(Long.class);
                var branch = sq.from(Branch.class);
                sq.select(cb.literal(1L));
                sq.where(cb.and(
                        cb.equal(branch.get("id"), root.get("branchId")),
                        cb.like(cb.lower(branch.get("name")), q)
                ));
                return cb.exists(sq);
            });
        }
        boolean byPaidDate = filter.getDateBasis() == BookingDateBasis.PAID;
        if (!byPaidDate && filter.getDateFrom() != null) {
            Instant start = filter.getDateFrom().atStartOfDay(ZONE).toInstant();
            spec = spec.and((root, query, cb) -> cb.greaterThanOrEqualTo(root.get("createdAt"), start));
        }
        if (!byPaidDate && filter.getDateTo() != null) {
            Instant end = filter.getDateTo().plusDays(1).atStartOfDay(ZONE).toInstant();
            spec = spec.and((root, query, cb) -> cb.lessThan(root.get("createdAt"), end));
        }
        if (filter.getMinAmount() != null) {
            spec = spec.and(amountAtLeast(filter.getMinAmount()));
        }
        if (filter.getMaxAmount() != null) {
            spec = spec.and(amountAtMost(filter.getMaxAmount()));
        }
        if (filter.getService() != null && !filter.getService().isBlank()) {
            String q = "%" + filter.getService().trim().toLowerCase() + "%";
            spec = spec.and((root, query, cb) -> {
                var sq = query.subquery(Long.class);
                var line = sq.from(BookingLineItem.class);
                sq.select(cb.literal(1L));
                sq.where(cb.and(
                        cb.equal(line.get("bookingId"), root.get("id")),
                        cb.like(cb.lower(line.get("serviceName")), q)
                ));
                return cb.exists(sq);
            });
        }
        if (filter.getStylist() != null && !filter.getStylist().isBlank()) {
            String q = "%" + filter.getStylist().trim().toLowerCase() + "%";
            spec = spec.and((root, query, cb) -> {
                var sq = query.subquery(Long.class);
                var line = sq.from(BookingLineItem.class);
                var staff = sq.from(Staff.class);
                sq.select(cb.literal(1L));
                sq.where(cb.and(
                        cb.equal(line.get("bookingId"), root.get("id")),
                        cb.equal(line.get("staffId"), staff.get("id")),
                        cb.like(cb.lower(staff.get("name")), q)
                ));
                return cb.exists(sq);
            });
        }

        return spec;
    }

    /** Payments of this tenant, within the range when the filter's dates are payment dates. */
    public static Predicate paymentInScope(
            From<?, Payment> payment, CriteriaBuilder cb, UUID tenantId, BookingListFilter filter) {
        List<Predicate> all = new ArrayList<>();
        if (tenantId != null) {
            all.add(cb.equal(payment.get("tenantId"), tenantId));
        }
        if (filter.getDateBasis() == BookingDateBasis.PAID) {
            if (filter.getDateFrom() != null) {
                all.add(cb.greaterThanOrEqualTo(
                        payment.get("paidAt"), filter.getDateFrom().atStartOfDay(ZONE).toInstant()));
            }
            if (filter.getDateTo() != null) {
                all.add(cb.lessThan(
                        payment.get("paidAt"), filter.getDateTo().plusDays(1).atStartOfDay(ZONE).toInstant()));
            }
        }
        return cb.and(all.toArray(Predicate[]::new));
    }

    /** Zero amounts do not match: a free bill saved as "cash" adds nothing to the cash received. */
    private static Predicate paidBy(
            From<?, Payment> payment, AbstractQuery<?> query, CriteriaBuilder cb, PaymentMode method) {
        if (method == null) {
            return cb.conjunction();
        }
        Predicate direct = cb.and(
                cb.equal(payment.get("mode"), method), cb.notEqual(payment.get("amount"), BigDecimal.ZERO));
        if (method == PaymentMode.SPLIT) {
            return direct;
        }
        var sq = query.subquery(Long.class);
        var split = sq.from(PaymentSplit.class);
        sq.select(cb.literal(1L));
        sq.where(cb.and(
                cb.equal(split.get("paymentId"), payment.get("id")),
                cb.equal(split.get("mode"), method),
                cb.notEqual(split.get("amount"), BigDecimal.ZERO)));
        return cb.or(direct, cb.and(cb.equal(payment.get("mode"), PaymentMode.SPLIT), cb.exists(sq)));
    }

    private static Specification<Booking> amountAtLeast(java.math.BigDecimal min) {
        return (root, query, cb) -> {
            var sq = query.subquery(Long.class);
            var invoice = sq.from(Invoice.class);
            sq.select(cb.literal(1L));
            sq.where(cb.and(
                    cb.equal(invoice.get("bookingId"), root.get("id")),
                    cb.isNull(invoice.get("deletedAt")),
                    cb.greaterThanOrEqualTo(invoice.get("grandTotal"), min)
            ));
            return cb.exists(sq);
        };
    }

    private static Specification<Booking> amountAtMost(java.math.BigDecimal max) {
        return (root, query, cb) -> {
            var sq = query.subquery(Long.class);
            var invoice = sq.from(Invoice.class);
            sq.select(cb.literal(1L));
            sq.where(cb.and(
                    cb.equal(invoice.get("bookingId"), root.get("id")),
                    cb.isNull(invoice.get("deletedAt")),
                    cb.lessThanOrEqualTo(invoice.get("grandTotal"), max)
            ));
            return cb.exists(sq);
        };
    }
}
