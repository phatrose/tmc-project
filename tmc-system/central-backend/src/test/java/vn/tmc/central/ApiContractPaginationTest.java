package vn.tmc.central;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import vn.tmc.central.reportingaudit.api.ReportingSources;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.systemadmin.internal.controller.PreviewSystemAdminController;
import vn.tmc.central.usermgmt.api.ActorContext;
import vn.tmc.central.usermgmt.api.PageResponse;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.contracts.Page;
import vn.tmc.contracts.Pagination;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Contract API thống nhất: pagination biên/tràn, totalPages, field validation 400, Accept/unknown param. */
class ApiContractPaginationTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void hugePageReturnsEmptyWithoutOverflow() {
        List<Integer> all = List.of(1, 2, 3);
        assertThat(Pagination.slice(all, Integer.MAX_VALUE, 100)).isEmpty();
        assertThat(Pagination.slice(all, 1, 2)).containsExactly(3);
        assertThat(Pagination.totalPages(3, 2)).isEqualTo(2);
        assertThat(Pagination.totalPages(0, 20)).isZero();
        assertThatThrownBy(() -> Pagination.validate(-1, 20))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("page:");
        assertThatThrownBy(() -> Pagination.validate(0, 101))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size:");
        assertThatThrownBy(() -> Pagination.validate(0, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size:");
    }

    @Test void pageShapesCarryTotalPages() throws Exception {
        assertThat(new Page<>(List.of(1), 0, 2, 3).totalPages()).isEqualTo(2);
        assertThat(new PageResponse<>(List.of(1), 0, 2, 3).totalPages()).isEqualTo(2);
        assertThat(new ReportingSources.Page<>(List.of(1), 0, 2, 3).totalPages()).isEqualTo(2);
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        assertThat(mapper.writeValueAsString(new Page<>(List.of(), Integer.MAX_VALUE, 100, 3)))
                .contains("\"totalPages\":1").contains("\"totalElements\":3");
    }

    private PreviewSystemAdminController adminController() {
        ActorContext admin = new ActorContext("00000000-0000-4000-8000-000000000099", null,
                List.of(Role.ADMIN), List.of("system.manage"), List.of(), List.of(), ActorContext.SCOPE_GLOBAL);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(admin, null, List.of()));
        Administration administration = (Administration) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{Administration.class},
                (proxy, method, args) -> List.class.isAssignableFrom(method.getReturnType()) ? List.of() : null);
        List<GateView> gates = List.of(
                new GateView("g1", "f1", "IN"), new GateView("g2", "f1", "OUT"),
                new GateView("g3", "f1", "IN"));
        GateManagement gateManagement = (GateManagement) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{GateManagement.class},
                (proxy, method, args) -> "findAllGates".equals(method.getName()) ? gates
                        : List.class.isAssignableFrom(method.getReturnType()) ? List.of() : null);
        return new PreviewSystemAdminController(administration, gateManagement);
    }

    @Test void adminMissingFieldsAre400NamingFieldsNot500() {
        var controller = adminController();
        assertThatThrownBy(() -> controller.registerGate(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("id").hasMessageContaining("factoryId")
                .hasMessageContaining("name").hasMessageContaining("direction");
        assertThatThrownBy(() -> controller.registerGate(Map.of("surprise", "x")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("surprise");
        assertThatThrownBy(() -> controller.submitDsr(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("employeeId").hasMessageContaining("requestType");
        assertThatThrownBy(() -> controller.processDsr("DSR-1", Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status");
        assertThatThrownBy(() -> controller.updateConfiguration("retention.online-years", Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("value");
        assertThatThrownBy(() -> controller.updateGateStatus("g1", Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status");
    }

    @Test void adminPagedEndpointsHugePageAndBounds() {
        var controller = adminController();
        Map<String, Object> page = controller.listGatesPaged(null, Integer.MAX_VALUE, 100);
        assertThat((List<?>) page.get("items")).isEmpty();
        assertThat(page.get("totalElements")).isEqualTo(3);
        assertThat(page.get("totalPages")).isEqualTo(1L);
        assertThat(page.get("page")).isEqualTo(Integer.MAX_VALUE);
        assertThatThrownBy(() -> controller.listGatesPaged(null, -1, 20))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("page:");
        assertThatThrownBy(() -> controller.listGatesPaged(null, 0, 101))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size:");
        assertThatThrownBy(() -> controller.listPrivacyRequests(Integer.MAX_VALUE, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size:");
        assertThat(controller.listPrivacyRequests(Integer.MAX_VALUE, 20).get("totalPages")).isEqualTo(0L);
    }

    record Input(String name) {}
    @RestController static class Fixture {
        @GetMapping("/fixture/items") Map<String, Object> items(
                @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
            return Map.of("items", List.of(), "page", page, "size", size);
        }
        @GetMapping("/fixture/by-uuid") Map<String, String> byUuid(@RequestParam UUID employeeId) {
            return Map.of("employeeId", employeeId.toString());
        }
        @PostMapping("/fixture/echo") Input echo(@RequestBody Input input) { return input; }
    }

    private MockMvc mvc() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder();
        new PlatformConfiguration().wireTime().customize(mapper);
        return MockMvcBuilders.standaloneSetup(new Fixture())
                .setControllerAdvice(new ApiExceptionHandler())
                .addInterceptors(new UnknownQueryParameterInterceptor())
                .setMessageConverters(new JacksonJsonHttpMessageConverter(mapper.build()))
                .build();
    }

    @Test void acceptHtmlIs406NotFake401() throws Exception {
        mvc().perform(get("/fixture/items").accept("text/html"))
                .andExpect(status().isNotAcceptable())
                .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
    }

    @Test void unknownQueryParamAndBadUuidAndUnknownFieldAre400NamingField() throws Exception {
        mvc().perform(get("/fixture/items").param("bogus", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("bogus")));
        mvc().perform(get("/fixture/by-uuid").param("employeeId", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("employeeId")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("UUID")));
        mvc().perform(post("/fixture/echo").contentType("application/json")
                        .content("{\"name\":\"a\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("role")));
    }
}
