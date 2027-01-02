package com.salonplatform.service;

import com.salonplatform.domain.entity.BookingLineItem;
import com.salonplatform.domain.entity.BranchService;
import com.salonplatform.domain.entity.CustomerPackageEntitlement;
import com.salonplatform.domain.entity.CustomerPackageSubscription;
import com.salonplatform.domain.entity.ServicePackagePlan;
import com.salonplatform.domain.enums.PackagePlanType;
import com.salonplatform.domain.repository.BranchServiceRepository;
import com.salonplatform.domain.repository.CustomerPackageEntitlementRepository;
import com.salonplatform.domain.repository.CustomerPackageSubscriptionRepository;
import com.salonplatform.domain.repository.ServicePackagePlanRepository;
import com.salonplatform.dto.billing.BillLinePreview;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Staff sale value of a service redeemed from a prepaid package: its share of what the guest actually paid
 * for the package (not the list price, and not the package sale itself). A ₹6,000 package of five ₹1,800
 * massages credits ₹1,200 per massage. Package prices are collected as-is, so GST is never added on top.
 */
@Service
@RequiredArgsConstructor
public class PackageStaffSaleImputationService {

    private static final int SCALE = 2;
    private static final RoundingMode ROUND = RoundingMode.HALF_UP;

    private final CustomerPackageSubscriptionRepository subscriptionRepository;
    private final CustomerPackageEntitlementRepository entitlementRepository;
    private final ServicePackagePlanRepository planRepository;
    private final BranchServiceRepository branchServiceRepository;

    /** {@code listAmount} is the undiscounted catalog value; {@code finalAmount} is what staff are credited. */
    public record ImputedLineAmounts(BigDecimal listAmount, BigDecimal finalAmount) {}

    /**
     * @return imputed amounts when line redeems a package; {@code null} for normal cash lines
     */
    public ImputedLineAmounts imputeForStaffSale(BookingLineItem line, BillLinePreview preview) {
        if (line.getPackageSubscriptionId() == null) {
            return null;
        }
        CustomerPackageSubscription sub = subscriptionRepository.findById(line.getPackageSubscriptionId())
                .orElse(null);
        if (sub == null) {
            return null;
        }
        ServicePackagePlan plan = planRepository.findById(sub.getPlanId()).orElse(null);

        BigDecimal qty = BigDecimal.valueOf(line.getQuantity() != null && line.getQuantity() > 0 ? line.getQuantity() : 1);
        BigDecimal listAmount = resolveBranchListPrice(line).multiply(qty).setScale(SCALE, ROUND);

        if (effectivePlanType(sub, plan) == PackagePlanType.VALUE_CREDIT) {
            // The line total is what the redemption drew from the credit balance.
            BigDecimal creditUsed = preview != null && preview.getLineTotal() != null
                    && preview.getLineTotal().signum() > 0 ? preview.getLineTotal() : listAmount;
            return new ImputedLineAmounts(listAmount,
                    creditUsed.multiply(packageSaleDiscountFactor(sub, plan)).setScale(SCALE, ROUND));
        }

        BigDecimal share = bundleShare(sub, line, qty);
        if (share == null) {
            // Service no longer matches the package contents: fall back to the package's overall discount.
            share = listAmount.multiply(packageSaleDiscountFactor(sub, plan)).setScale(SCALE, ROUND);
        }
        return new ImputedLineAmounts(listAmount, share);
    }

    /**
     * Splits the amount paid across everything the guest bought, weighted by list price. Uses the contents saved
     * at purchase, so the shares always add up to the amount paid even if the plan or prices change later.
     */
    private BigDecimal bundleShare(CustomerPackageSubscription sub, BookingLineItem line, BigDecimal qty) {
        List<CustomerPackageEntitlement> items =
                entitlementRepository.findBySubscriptionIdOrderByServiceNameAsc(sub.getId());
        BigDecimal totalWeight = BigDecimal.ZERO;
        BigDecimal unitWeight = null;
        for (CustomerPackageEntitlement item : items) {
            BigDecimal weight = items.size() == 1 ? BigDecimal.ONE
                    : branchServiceRepository.findByBranchIdAndServiceId(sub.getBranchId(), item.getServiceId())
                            .map(BranchService::getPrice)
                            .orElse(BigDecimal.ZERO);
            totalWeight = totalWeight.add(weight.multiply(BigDecimal.valueOf(item.getQuantityTotal())));
            if (item.getServiceId().equals(line.getServiceId())) {
                unitWeight = weight;
            }
        }
        if (unitWeight == null || totalWeight.signum() <= 0) {
            return null;
        }
        return amountPaid(sub).multiply(unitWeight).multiply(qty).divide(totalWeight, SCALE, ROUND);
    }

    private static BigDecimal amountPaid(CustomerPackageSubscription sub) {
        return sub.getAmountPaid() != null ? sub.getAmountPaid().max(BigDecimal.ZERO) : BigDecimal.ZERO;
    }

    /**
     * Prepaid discount ratio: amount customer paid ÷ reference value of the package (list total or credit).
     */
    public static BigDecimal packageSaleDiscountFactor(
            CustomerPackageSubscription sub,
            ServicePackagePlan plan) {
        BigDecimal paid = amountPaid(sub);
        BigDecimal reference;
        if (effectivePlanType(sub, plan) == PackagePlanType.VALUE_CREDIT) {
            reference = sub.getCreditTotal() != null ? sub.getCreditTotal() : BigDecimal.ZERO;
            if (reference.compareTo(BigDecimal.ZERO) <= 0 && plan != null && plan.getCreditValue() != null) {
                reference = plan.getCreditValue();
            }
        } else {
            reference = plan != null && plan.getListPriceTotal() != null
                    ? plan.getListPriceTotal()
                    : BigDecimal.ZERO;
        }
        if (reference.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ONE;
        }
        return paid.divide(reference, 6, ROUND).min(BigDecimal.ONE);
    }

    static PackagePlanType effectivePlanType(CustomerPackageSubscription sub, ServicePackagePlan plan) {
        if (sub.getPlanType() == PackagePlanType.VALUE_CREDIT) {
            return PackagePlanType.VALUE_CREDIT;
        }
        if (sub.getCreditTotal() != null && sub.getCreditTotal().compareTo(BigDecimal.ZERO) > 0) {
            return PackagePlanType.VALUE_CREDIT;
        }
        if (plan != null && plan.getPlanType() == PackagePlanType.VALUE_CREDIT) {
            return PackagePlanType.VALUE_CREDIT;
        }
        return PackagePlanType.SERVICE_BUNDLE;
    }

    private BigDecimal resolveBranchListPrice(BookingLineItem line) {
        if (line.getBranchServiceId() != null) {
            return branchServiceRepository.findById(line.getBranchServiceId())
                    .map(bs -> bs.getPrice() != null ? bs.getPrice() : BigDecimal.ZERO)
                    .orElse(line.getUnitPrice() != null ? line.getUnitPrice() : BigDecimal.ZERO);
        }
        return line.getUnitPrice() != null ? line.getUnitPrice() : BigDecimal.ZERO;
    }
}
