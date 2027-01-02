package com.salonplatform.game;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Reads the paid bills the game is worked out from. */
@Component
@RequiredArgsConstructor
public class GameDataReader {

    static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    /** A customer record with more bills than this in 45 days is a shared "walk-in" record, not one person. */
    private static final int SHARED_RECORD_BILLS = 8;
    private static final int USUAL_LOOKBACK_DAYS = 60;

    private final NamedParameterJdbcTemplate jdbc;

    public List<GameRules.Line> lines(UUID tenantId, UUID branchId, LocalDate from) {
        return jdbc.query("""
                with bills as (
                    select i.booking_id, i.issued_at, i.customer_id,
                           i.grand_total - coalesce(i.package_fee_amount, 0) - coalesce(i.membership_fee_amount, 0) as paid
                    from invoices i join bookings b on b.id = i.booking_id
                    where i.tenant_id = :tenant and i.branch_id = :branch and i.deleted_at is null and i.issued_at >= :from
                      and b.status = 'COMPLETED' and b.deleted_at is null
                ), shared as (
                    select customer_id from invoices
                    where tenant_id = :tenant and branch_id = :branch and deleted_at is null and issued_at >= :recent
                    group by customer_id having count(*) > :sharedBills
                )
                select x.booking_id, x.issued_at, l.staff_id, l.service_name, coalesce(c.name, '') as category,
                       coalesce(l.quantity, 1) as qty,
                       sum(coalesce(l.quantity, 1)) over (partition by x.booking_id) as bill_units,
                       l.unit_price * coalesce(l.quantity, 1) as gross,
                       sum(l.unit_price * coalesce(l.quantity, 1)) over (partition by x.booking_id) as bill_gross,
                       x.paid, r.staff_rating,
                       (coalesce(cu.phone, '') <> '' and sh.customer_id is null) as own_number
                from bills x
                join booking_line_items l on l.booking_id = x.booking_id
                left join services s on s.id = l.service_id
                left join service_categories c on c.id = s.category_id
                left join customers cu on cu.id = x.customer_id
                left join shared sh on sh.customer_id = x.customer_id
                left join reviews r on r.visit_id = x.booking_id
                """, params(tenantId, branchId)
                .addValue("from", at(from))
                .addValue("recent", at(LocalDate.now(ZONE).minusDays(45)))
                .addValue("sharedBills", SHARED_RECORD_BILLS), (rs, n) -> {
            var when = rs.getTimestamp("issued_at").toInstant();
            BigDecimal billGross = rs.getBigDecimal("bill_gross");
            BigDecimal paid = billGross.signum() <= 0 ? BigDecimal.ZERO
                    : rs.getBigDecimal("gross").multiply(rs.getBigDecimal("paid").max(BigDecimal.ZERO))
                            .divide(billGross, 2, RoundingMode.HALF_UP);
            return new GameRules.Line(rs.getObject("booking_id", UUID.class), when, when.atZone(ZONE).toLocalDate(),
                    rs.getObject("staff_id", UUID.class), rs.getString("service_name"), rs.getString("category"),
                    rs.getInt("qty"), paid, rs.getInt("bill_units"), rs.getBoolean("own_number"),
                    (Integer) rs.getObject("staff_rating"));
        });
    }

    /** Categories that made up at least 5% of this person's recent work (and 8 services), so rewards go to new selling. */
    public Set<String> usualCategories(UUID tenantId, UUID staffId, LocalDate before) {
        return new TreeSet<>(jdbc.queryForList("""
                select category from (
                    select c.name as category, sum(coalesce(l.quantity, 1)) as n,
                           sum(sum(coalesce(l.quantity, 1))) over () as total
                    from invoices i
                    join booking_line_items l on l.booking_id = i.booking_id
                    join services s on s.id = l.service_id
                    join service_categories c on c.id = s.category_id
                    where i.tenant_id = :tenant and i.deleted_at is null and i.issued_at >= :from and i.issued_at < :to
                      and l.staff_id = :staff
                    group by c.name) t
                where n >= 8 and n * 20 >= total
                """, new MapSqlParameterSource("tenant", tenantId).addValue("staff", staffId)
                .addValue("from", at(before.minusDays(USUAL_LOOKBACK_DAYS))).addValue("to", at(before)), String.class));
    }

    public record MenuItem(String service, String category, BigDecimal price) {}

    /** Affordable add-ons on this branch's menu, cheapest first. */
    public List<MenuItem> addOnMenu(UUID tenantId, UUID branchId) {
        return jdbc.query("""
                select coalesce(nullif(bs.display_name_override, ''), s.name) as service, c.name as category, min(bs.price) as price
                from branch_services bs
                join services s on s.id = bs.service_id
                join service_categories c on c.id = s.category_id
                where bs.tenant_id = :tenant and bs.branch_id = :branch and bs.active and s.active
                  and bs.price between 149 and 999
                group by 1, 2 order by 3, 1
                """, params(tenantId, branchId), (rs, n) -> new MenuItem(rs.getString(1), rs.getString(2), rs.getBigDecimal(3)))
                .stream().filter(m -> GameRules.isAddOnService(m.category(), m.service())).toList();
    }

    private static MapSqlParameterSource params(UUID tenantId, UUID branchId) {
        return new MapSqlParameterSource("tenant", tenantId).addValue("branch", branchId);
    }

    private static Timestamp at(LocalDate day) {
        return Timestamp.from(day.atStartOfDay(ZONE).toInstant());
    }
}
