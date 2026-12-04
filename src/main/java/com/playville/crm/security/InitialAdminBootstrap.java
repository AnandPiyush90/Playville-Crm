package com.playville.crm.security;

import com.playville.crm.entity.Branch;
import com.playville.crm.entity.Staff;
import com.playville.crm.entity.enums.StaffRole;
import com.playville.crm.repository.BranchRepository;
import com.playville.crm.repository.StaffRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Creates the first admin on a brand-new database, which Flyway seeds with branches but no staff.
 *
 * <p>Runs only when PLAYVILLE_BOOTSTRAP_ADMIN_USERNAME and _PASSWORD are set AND the staff table is
 * empty, so it can never overwrite or add accounts on a database that is already in use. Remove the
 * variables from .env after the first successful login.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InitialAdminBootstrap implements ApplicationRunner {

    private static final int MIN_PASSWORD_LENGTH = 12;

    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.bootstrap-admin.username:}")    private String username;
    @Value("${app.bootstrap-admin.password:}")    private String password;
    @Value("${app.bootstrap-admin.email:}")       private String email;
    @Value("${app.bootstrap-admin.full-name:Administrator}") private String fullName;
    @Value("${app.bootstrap-admin.branch-code:}") private String branchCode;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!StringUtils.hasText(username) || !StringUtils.hasText(password)) return;
        if (staffRepository.count() > 0) {
            log.info("Bootstrap admin skipped: staff accounts already exist. Remove PLAYVILLE_BOOTSTRAP_ADMIN_* from .env.");
            return;
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException("PLAYVILLE_BOOTSTRAP_ADMIN_PASSWORD must be at least "
                    + MIN_PASSWORD_LENGTH + " characters");
        }
        Branch branch = StringUtils.hasText(branchCode)
                ? branchRepository.findByBranchCode(branchCode.trim())
                        .orElseThrow(() -> new IllegalStateException("Bootstrap admin branch not found: " + branchCode))
                : branchRepository.findAll().stream()
                        .min((a, b) -> a.getId().compareTo(b.getId()))
                        .orElseThrow(() -> new IllegalStateException("No branch exists for the bootstrap admin"));

        staffRepository.save(Staff.builder()
                .branch(branch)
                .fullName(fullName.trim())
                .email(StringUtils.hasText(email) ? email.trim().toLowerCase(java.util.Locale.ROOT) : null)
                .username(username.trim())
                .passwordHash(passwordEncoder.encode(password))
                .role(StaffRole.admin)
                .build());
        log.warn("Bootstrap admin '{}' created for branch {}. Remove PLAYVILLE_BOOTSTRAP_ADMIN_* from .env now.",
                username.trim(), branch.getBranchCode());
    }
}
