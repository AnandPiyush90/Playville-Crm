package com.playville.crm.security;

import com.playville.crm.context.BranchContext;
import io.jsonwebtoken.Claims;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider   jwtTokenProvider;
    private final StaffDetailsService staffDetailsService;

    @Override
    protected void doFilterInternal(HttpServletRequest  request,
                                    HttpServletResponse response,
                                    FilterChain         chain)
            throws ServletException, IOException {

        String token = extractToken(request);

        if (StringUtils.hasText(token) && jwtTokenProvider.validateToken(token)) {
            try {
                Claims claims = jwtTokenProvider.parseToken(token);
                // The token only proves identity; the account's current state is the source of truth,
                // so deactivation, password reset and role/branch changes take effect immediately.
                StaffPrincipal staff = (StaffPrincipal) staffDetailsService.loadUserByUsername(claims.getSubject());
                if (tokenVersionOf(claims.get("tokenVersion", Integer.class)) != tokenVersionOf(staff.getTokenVersion())) {
                    log.warn("Rejected revoked JWT for staff '{}'", staff.getUsername());
                } else {
                    BranchContext.set(staff.getBranchId(), staff.getBranchCode());

                    String role = staff.getRole().replaceFirst("^ROLE_", "").toLowerCase(Locale.ROOT);
                    var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + role));
                    var auth = new UsernamePasswordAuthenticationToken(
                            staff.getUsername(), null, authorities);
                    auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            } catch (UsernameNotFoundException e) {
                log.warn("Rejected JWT for missing or inactive staff account");
            } catch (Exception e) {
                log.error("Could not set authentication from JWT: {}", e.getMessage());
            }
        }

        try {
            chain.doFilter(request, response);
        } finally {
            BranchContext.clear();
        }
    }

    private static int tokenVersionOf(Integer version) {
        return version == null ? 0 : version;
    }

    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (StringUtils.hasText(header) && header.startsWith("Bearer ")) {
            return header.substring(7);
        }
        return null;
    }
}
