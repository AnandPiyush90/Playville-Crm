package com.playville.crm.service;

import com.playville.crm.config.FeatureFlagService;
import com.playville.crm.context.BranchContext;
import com.playville.crm.dto.purchase.PurchaseRequest;
import com.playville.crm.entity.*;
import com.playville.crm.exception.BusinessRuleException;
import com.playville.crm.repository.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PurchaseServiceTest {

    private final PurchaseRepository purchases = mock(PurchaseRepository.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final PlayvillePackageRepository packages = mock(PlayvillePackageRepository.class);
    private final BranchRepository branches = mock(BranchRepository.class);
    private final StaffRepository staff = mock(StaffRepository.class);
    private final CheckinRepository checkins = mock(CheckinRepository.class);
    private final CustomerEntitlementRepository entitlements = mock(CustomerEntitlementRepository.class);
    private final FeatureFlagService featureFlags = new FeatureFlagService(true);
    private final InvoiceService invoiceService = mock(InvoiceService.class);
    private final InvoiceRepository invoices = mock(InvoiceRepository.class);

    private final PurchaseService service = new PurchaseService(
            purchases, customers, packages, branches, staff, checkins, entitlements, featureFlags,
            invoiceService, invoices);

    @Test
    void purchasePackageReplaysExistingPurchaseForIdempotencyKey() {
        Customer customer = Customer.builder().id(20).phoneNumber("9999999999").parentName("Parent").build();
        PlayvillePackage pkg = PlayvillePackage.builder().id(30).packageName("Ten Sessions")
                .sessionsPurchased(10).pricePerSession(BigDecimal.TEN).totalPrice(new BigDecimal("100.00")).build();
        Purchase purchase = Purchase.builder().id(40).customer(customer).playvillePackage(pkg)
                .sessionsAdded(10).amountPaid(new BigDecimal("100.00")).gstAmount(new BigDecimal("18.00"))
                .discountApplied(BigDecimal.ZERO).balanceBefore(0).balanceAfter(10)
                .paymentMode(Purchase.PaymentMode.UPI).idempotencyKey("purchase-key").build();
        PurchaseRequest request = new PurchaseRequest();
        request.setCustomerId(20);
        request.setPackageId(30);
        request.setPaymentMode(Purchase.PaymentMode.UPI);

        when(purchases.findByIdempotencyKey("purchase-key")).thenReturn(Optional.of(purchase));
        when(invoices.findByPurchaseId(40)).thenReturn(Optional.empty());

        var response = service.purchasePackage(request, "admin", "purchase-key");

        assertEquals(40, response.getId());
        assertEquals(10, response.getBalanceAfter());
        verifyNoInteractions(customers, packages, branches, staff, checkins, entitlements);
        verify(invoiceService).ensurePurchaseReceipt(purchase, "admin");
        verify(purchases, never()).save(any());
    }

    @AfterEach
    void clearContext() {
        BranchContext.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsDiscountLargerThanPackagePriceEvenForAdmin() {
        PurchaseRequest request = discountedPurchase(new BigDecimal("150.00"));
        loginAs("admin");

        BusinessRuleException ex = assertThrows(BusinessRuleException.class,
                () -> service.purchasePackage(request, "admin", null));
        assertTrue(ex.getMessage().contains("DISCOUNT_EXCEEDS_PRICE"));
        verify(purchases, never()).save(any());
    }

    @Test
    void staffDiscountIsCappedButManagerCanApplyMore() {
        loginAs("staff");
        BusinessRuleException ex = assertThrows(BusinessRuleException.class,
                () -> service.purchasePackage(discountedPurchase(new BigDecimal("10.01")), "staff", null));
        assertTrue(ex.getMessage().contains("DISCOUNT_APPROVAL_REQUIRED"));

        verify(purchases, never()).saveAndFlush(any());

        loginAs("manager");
        assertDoesNotThrow(() -> service.purchasePackage(discountedPurchase(new BigDecimal("50.00")), "manager", null));
        verify(purchases).saveAndFlush(argThat(p -> p.getAmountPaid().compareTo(new BigDecimal("50.00")) == 0));
    }

    private PurchaseRequest discountedPurchase(BigDecimal discount) {
        Customer customer = Customer.builder().id(20).phoneNumber("9999999999").parentName("Parent").globalSessionBalance(0).build();
        PlayvillePackage pkg = PlayvillePackage.builder().id(30).packageName("Ten Sessions").isActive(true)
                .sessionsPurchased(10).sessionsTotal(10).pricePerSession(BigDecimal.TEN).totalPrice(new BigDecimal("100.00")).build();
        Branch branch = Branch.builder().id(1).build();
        lenient().when(customers.findByIdForUpdate(20)).thenReturn(Optional.of(customer));
        lenient().when(packages.findById(30)).thenReturn(Optional.of(pkg));
        lenient().when(branches.findById(1)).thenReturn(Optional.of(branch));
        BranchContext.set(1, "PV1");

        PurchaseRequest request = new PurchaseRequest();
        request.setCustomerId(20);
        request.setPackageId(30);
        request.setPaymentMode(Purchase.PaymentMode.UPI);
        request.setDiscountApplied(discount);
        return request;
    }

    private static void loginAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                role, null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }
}
