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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PackageStaffSaleImputationServiceTest {

    private final CustomerPackageSubscriptionRepository subs = mock(CustomerPackageSubscriptionRepository.class);
    private final CustomerPackageEntitlementRepository entitlements = mock(CustomerPackageEntitlementRepository.class);
    private final ServicePackagePlanRepository plans = mock(ServicePackagePlanRepository.class);
    private final BranchServiceRepository branchServices = mock(BranchServiceRepository.class);
    private final PackageStaffSaleImputationService service =
            new PackageStaffSaleImputationService(subs, entitlements, plans, branchServices);

    private final UUID branchId = UUID.randomUUID();
    private final CustomerPackageSubscription sub = CustomerPackageSubscription.builder()
            .id(UUID.randomUUID()).branchId(branchId).planId(UUID.randomUUID())
            .planType(PackagePlanType.SERVICE_BUNDLE).build();
    private final List<CustomerPackageEntitlement> contents = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(subs.findById(sub.getId())).thenReturn(Optional.of(sub));
        when(entitlements.findBySubscriptionIdOrderByServiceNameAsc(sub.getId())).thenReturn(contents);
    }

    /** Adds a service to the package and returns a bill line redeeming it. GST rate is set on purpose: it must be ignored. */
    private BookingLineItem redeem(String listPrice, int inPackage, int qty) {
        UUID serviceId = UUID.randomUUID();
        BranchService bs = BranchService.builder().id(UUID.randomUUID()).branchId(branchId).serviceId(serviceId)
                .price(new BigDecimal(listPrice)).build();
        when(branchServices.findById(bs.getId())).thenReturn(Optional.of(bs));
        when(branchServices.findByBranchIdAndServiceId(branchId, serviceId)).thenReturn(Optional.of(bs));
        contents.add(CustomerPackageEntitlement.builder().subscriptionId(sub.getId()).serviceId(serviceId)
                .quantityTotal(inPackage).quantityRemaining(0).build());
        return BookingLineItem.builder().id(UUID.randomUUID()).branchServiceId(bs.getId()).serviceId(serviceId)
                .packageSubscriptionId(sub.getId()).unitPrice(BigDecimal.ZERO).quantity(qty)
                .gstRate(new BigDecimal("18")).build();
    }

    private BigDecimal credited(BookingLineItem line) {
        return service.imputeForStaffSale(line, null).finalAmount();
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(new BigDecimal(expected), actual.setScale(2));
    }

    @Test
    void staffGetTheirShareOfThePackagePriceWithoutGst() {
        sub.setAmountPaid(new BigDecimal("6000"));
        BookingLineItem swedish = redeem("1800", 5, 1);

        assertMoney("1200.00", credited(swedish));
        assertMoney("1800.00", service.imputeForStaffSale(swedish, null).listAmount());
        swedish.setQuantity(2);
        assertMoney("2400.00", credited(swedish));
    }

    @Test
    void mixedPackageSharesAddUpToTheAmountPaid() {
        sub.setAmountPaid(new BigDecimal("2100"));
        BookingLineItem facial = redeem("1000", 2, 2);
        BookingLineItem threading = redeem("100", 10, 10);

        assertMoney("1400.00", credited(facial));
        assertMoney("700.00", credited(threading));
    }

    @Test
    void laterPriceRiseDoesNotChangeTheShare() {
        sub.setAmountPaid(new BigDecimal("6000"));
        BookingLineItem swedish = redeem("1800", 5, 1);
        branchServices.findById(swedish.getBranchServiceId()).orElseThrow().setPrice(new BigDecimal("2500"));

        assertMoney("1200.00", credited(swedish));
    }

    @Test
    void freePackageCreditsNothingInsteadOfListPrice() {
        sub.setAmountPaid(BigDecimal.ZERO);

        assertMoney("0.00", credited(redeem("1800", 5, 1)));
    }

    @Test
    void valueCreditIsScaledByPricePaidForTheCredit() {
        sub.setPlanType(PackagePlanType.VALUE_CREDIT);
        sub.setAmountPaid(new BigDecimal("10000"));
        sub.setCreditTotal(new BigDecimal("13000"));
        BookingLineItem line = redeem("1300", 1, 1);

        assertMoney("1000.00", service.imputeForStaffSale(line,
                BillLinePreview.builder().lineTotal(new BigDecimal("1300")).build()).finalAmount());
        assertMoney("1000.00", credited(line));
    }

    @Test
    void serviceOutsideThePackageUsesTheOverallDiscount() {
        sub.setAmountPaid(new BigDecimal("6000"));
        when(plans.findById(sub.getPlanId())).thenReturn(Optional.of(ServicePackagePlan.builder()
                .listPriceTotal(new BigDecimal("9000")).planType(PackagePlanType.SERVICE_BUNDLE).build()));
        BookingLineItem line = redeem("1800", 5, 1);
        contents.clear();

        assertEquals(0, new BigDecimal("1200").compareTo(credited(line).setScale(0, java.math.RoundingMode.HALF_UP)));
    }

    @Test
    void normalLinesAreNotTouched() {
        assertNull(service.imputeForStaffSale(BookingLineItem.builder().unitPrice(BigDecimal.TEN).build(), null));
    }
}
