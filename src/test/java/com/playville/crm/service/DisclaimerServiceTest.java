package com.playville.crm.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.playville.crm.context.BranchContext;
import com.playville.crm.dto.disclaimer.DisclaimerView;
import com.playville.crm.dto.disclaimer.DraftRequest;
import com.playville.crm.entity.Branch;
import com.playville.crm.entity.Customer;
import com.playville.crm.entity.CustomerOnboardingDraft;
import com.playville.crm.entity.DisclaimerAcceptance;
import com.playville.crm.entity.DisclaimerSigningRequest;
import com.playville.crm.entity.DisclaimerTemplate;
import com.playville.crm.exception.BusinessRuleException;
import com.playville.crm.repository.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class DisclaimerServiceTest {
    private final DisclaimerTemplateRepository templates = mock(DisclaimerTemplateRepository.class);
    private final BranchRepository branches = mock(BranchRepository.class);
    private final DisclaimerAcceptanceRepository acceptances = mock(DisclaimerAcceptanceRepository.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final CustomerOnboardingDraftRepository drafts = mock(CustomerOnboardingDraftRepository.class);
    private final DisclaimerSigningRequestRepository requests = mock(DisclaimerSigningRequestRepository.class);
    private final DisclaimerService service = new DisclaimerService(
            templates, drafts, requests, acceptances,
            branches, new ObjectMapper(), mock(BranchEmailService.class), mock(NotificationDeliveryService.class),
            mock(EmailTemplateService.class), mock(PlayvilleDisclaimerCopy.class), mock(DisclaimerStatusStream.class),
            customers);

    @AfterEach
    void clearContext() {
        BranchContext.clear();
    }

    @Test
    void homeBranchSeesFullAcceptanceHistory() {
        Customer customer = Customer.builder().id(7).homeBranch(Branch.builder().id(1).build()).build();
        when(customers.findById(7)).thenReturn(Optional.of(customer));
        BranchContext.set(1, "PV1");

        service.customerAcceptances(7);

        verify(acceptances).findByCustomerIdOrderByAcceptedAtDesc(7);
        verify(acceptances, never()).findByCustomerIdAndBranchIdOrderByAcceptedAtDesc(any(), any());
    }

    @Test
    void otherBranchOnlySeesAcceptancesSignedAtThatBranch() {
        Customer customer = Customer.builder().id(7).homeBranch(Branch.builder().id(1).build()).build();
        when(customers.findById(7)).thenReturn(Optional.of(customer));
        BranchContext.set(2, "PV2");

        service.customerAcceptances(7);

        verify(acceptances).findByCustomerIdAndBranchIdOrderByAcceptedAtDesc(7, 2);
        verify(acceptances, never()).findByCustomerIdOrderByAcceptedAtDesc(any());
    }

    @Test
    void disabledPolicyDoesNotBlockCustomer() {
        Branch branch = Branch.builder().disclaimerRequiredForPhysicalVisit(false).build();
        assertThat(service.current(new Customer(), branch)).isTrue();
    }

    @Test
    void enabledPolicyRequiresAValidAcceptance() {
        Branch branch = Branch.builder().id(1).disclaimerRequiredForPhysicalVisit(true).build();
        assertThat(service.current(new Customer(), branch)).isFalse();
    }

    @Test
    void newActiveVersionRequiresResigningWhenConfigured() {
        DisclaimerTemplate oldTemplate = DisclaimerTemplate.builder().id(10L).build();
        DisclaimerTemplate activeTemplate = DisclaimerTemplate.builder().id(11L).build();
        DisclaimerAcceptance acceptance = DisclaimerAcceptance.builder().template(oldTemplate).status("VALID").build();
        Customer customer = Customer.builder().currentDisclaimerAcceptance(acceptance).build();
        Branch branch = Branch.builder().id(1).disclaimerRequiredForPhysicalVisit(true)
                .disclaimerResignOnNewVersion(true).activeDisclaimerTemplate(activeTemplate).build();

        assertThat(service.current(customer, branch)).isFalse();
    }

    @Test
    void publishAssignsTheTemplateAsActiveOnTheBranch() {
        BranchContext.set(1, "NAL");
        Branch branch = Branch.builder().id(1).disclaimerRequiredForPhysicalVisit(true).tabletSignatureEnabled(true).build();
        DisclaimerTemplate draft = DisclaimerTemplate.builder().id(9L).branch(branch).status("DRAFT")
                .templateCode("PLAYVILLE_WAIVER").version("1.0").title("PlayVille Guardian Disclaimer")
                .contentHtml("<p>I accept the risks of indoor play.</p>").build();
        when(templates.findById(9L)).thenReturn(Optional.of(draft));
        when(branches.findByIdWithDisclaimerTemplate(1)).thenReturn(Optional.of(branch));
        when(branches.save(branch)).thenReturn(branch);

        DisclaimerView published = service.publish(9L);

        assertThat(published.getStatus()).isEqualTo("PUBLISHED");
        assertThat(draft.getStatus()).isEqualTo("PUBLISHED");
        assertThat(draft.getContentSha256()).isNotBlank();
        assertThat(branch.getActiveDisclaimerTemplate()).isSameAs(draft);
        verify(branches).save(branch);
    }

    @Test
    void startTabletSigningCreatesDraftAndRequestInOneCall() {
        Branch branch = signingBranch(true);
        when(drafts.save(any(CustomerOnboardingDraft.class))).thenAnswer(inv -> {
            CustomerOnboardingDraft d = inv.getArgument(0);
            d.setId(41L);
            when(drafts.findById(41L)).thenReturn(Optional.of(d));
            return d;
        });
        when(requests.save(any(DisclaimerSigningRequest.class))).thenAnswer(inv -> {
            DisclaimerSigningRequest q = inv.getArgument(0);
            q.setId(77L);
            return q;
        });

        DisclaimerView view = service.startTabletSigning(draftRequest(), "key-1");

        assertThat(view.getId()).isEqualTo(77L);
        assertThat(view.getDraftId()).isEqualTo(41L);
        assertThat(view.getContentHtml()).isEqualTo("<p>Play safely.</p>");
        verify(requests).findByBranchIdAndIdempotencyKey(1, "key-1:tablet");
        assertThat(branch.getActiveDisclaimerTemplate().getTitle()).isEqualTo(view.getTitle());
    }

    @Test
    void startTabletSigningRefusesWhenTabletSigningIsDisabled() {
        signingBranch(false);
        when(drafts.save(any(CustomerOnboardingDraft.class))).thenAnswer(inv -> {
            CustomerOnboardingDraft d = inv.getArgument(0);
            d.setId(42L);
            when(drafts.findById(42L)).thenReturn(Optional.of(d));
            return d;
        });

        assertThatThrownBy(() -> service.startTabletSigning(draftRequest(), "key-2"))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("Tablet signing is disabled");
        verify(requests, never()).save(any());
    }

    @Test
    void activeTemplateReturnsTheBranchDisclaimerText() {
        signingBranch(true);

        DisclaimerView view = service.activeTemplate();

        assertThat(view.getTitle()).isEqualTo("PlayVille Guardian Disclaimer");
        assertThat(view.getContentHtml()).isEqualTo("<p>Play safely.</p>");
    }

    private Branch signingBranch(boolean tabletEnabled) {
        BranchContext.set(1, "NAL");
        DisclaimerTemplate active = DisclaimerTemplate.builder().id(5L).status("PUBLISHED")
                .templateCode("PLAYVILLE_WAIVER").version("1.0").title("PlayVille Guardian Disclaimer")
                .contentHtml("<p>Play safely.</p>").build();
        Branch branch = Branch.builder().id(1).tabletSignatureEnabled(tabletEnabled).activeDisclaimerTemplate(active).build();
        when(branches.findByIdWithDisclaimerTemplate(1)).thenReturn(Optional.of(branch));
        return branch;
    }

    private static DraftRequest draftRequest() {
        DraftRequest r = new DraftRequest();
        r.setParentName("Guardian");
        r.setPhoneNumber("98765 43210");
        r.setVisitPurpose("COMPLIMENTARY_TRIAL");
        r.setChildren(List.of(Map.of("kidName", "Kid", "dob", "2022-01-01")));
        return r;
    }
}
