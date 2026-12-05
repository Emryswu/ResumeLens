package com.arthur.jdragresume.security;

import com.arthur.jdragresume.dto.user.UserRequest;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.GlobalExceptionHandler;
import com.arthur.jdragresume.repository.AppUserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CurrentUserServiceTests {
    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void anonymousPrincipalNeverResolvesEvenIfThereIsAnAnonymousUserRow() {
        AppUser anonymousUser = new AppUser();
        anonymousUser.setUsername("anonymousUser");
        AppUserRepository repository = (AppUserRepository) Proxy.newProxyInstance(
                AppUserRepository.class.getClassLoader(),
                new Class<?>[]{AppUserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByUsername" -> Optional.of(anonymousUser);
                    case "findById" -> Optional.of(anonymousUser);
                    case "toString" -> "FakeAppUserRepository";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        CurrentUserService service = new CurrentUserService(repository);
        assertEquals("UNAUTHORIZED", assertThrows(BusinessException.class, service::getCurrentUser).getCode());
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "anonymous", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))
        ));
        assertEquals("UNAUTHORIZED", assertThrows(BusinessException.class, service::getCurrentUser).getCode());
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "anonymous", new JwtUserPrincipal(7L, "anonymousUser"),
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))
        ));
        assertEquals("UNAUTHORIZED", assertThrows(BusinessException.class, service::getCurrentUser).getCode());
    }

    @Test
    void deletedAuthenticatedUserThrowsUnauthorizedBusinessException() {
        AppUserRepository repository = (AppUserRepository) Proxy.newProxyInstance(
                AppUserRepository.class.getClassLoader(),
                new Class<?>[]{AppUserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findById" -> Optional.empty();
                    default -> throw new AssertionError("Only lookup by ID is allowed: " + method.getName());
                }
        );
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new JwtUserPrincipal(99L, "ghost"), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        ));
        assertEquals("UNAUTHORIZED",
                assertThrows(BusinessException.class, new CurrentUserService(repository)::getCurrentUser).getCode());
    }

    @Test
    void unauthenticatedCurrentUserMapsToHttp401InsteadOf500InMvc() throws Exception {
        AppUserRepository repository = (AppUserRepository) Proxy.newProxyInstance(
                AppUserRepository.class.getClassLoader(),
                new Class<?>[]{AppUserRepository.class},
                (proxy, method, args) -> Optional.empty()
        );
        CurrentUserService currentUserService = new CurrentUserService(repository);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("globalExceptionHandler", new GlobalExceptionHandler());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController(currentUserService))
                .setControllerAdvice(new UnauthorizedBusinessExceptionAdvice(beans.getBeanProvider(GlobalExceptionHandler.class)))
                .build();

        mvc.perform(get("/test/current-user"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void jwtPrincipalResolvesUserByIdWithoutUsernameLookup() {
        AppUser user = new AppUser();
        user.setUsername("alice");
        AppUserRepository repository = (AppUserRepository) Proxy.newProxyInstance(
                AppUserRepository.class.getClassLoader(),
                new Class<?>[]{AppUserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findById" -> Long.valueOf(5L).equals(args[0]) ? Optional.of(user) : Optional.empty();
                    default -> throw new AssertionError("Only lookup by ID is allowed: " + method.getName());
                }
        );
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new JwtUserPrincipal(5L, "ALICE"), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        ));
        assertSame(user, new CurrentUserService(repository).getCurrentUser());
    }

    @Test
    void userRequestHasSeparateCurrentPassword() {
        assertTrue(Arrays.stream(UserRequest.class.getRecordComponents())
                .anyMatch(component -> component.getName().equals("currentPassword")));
    }

    @RestController
    static class ProbeController {
        private final CurrentUserService currentUserService;

        ProbeController(CurrentUserService currentUserService) {
            this.currentUserService = currentUserService;
        }

        @GetMapping("/test/current-user")
        String current() {
            return currentUserService.getCurrentUser().getUsername();
        }
    }
}
