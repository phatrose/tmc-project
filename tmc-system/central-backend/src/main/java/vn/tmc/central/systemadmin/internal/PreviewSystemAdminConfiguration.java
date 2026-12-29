package vn.tmc.central.systemadmin.internal;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.EvacuationManagement;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.internal.repository.*;
import vn.tmc.central.systemadmin.internal.repository.JdbcSystemAdminRepositories.*;
import vn.tmc.central.systemadmin.internal.service.AdministrationService;
import vn.tmc.central.systemadmin.internal.service.EvacuationService;
import vn.tmc.central.systemadmin.internal.service.GateConfigurationService;

/**
 * PHỤ TRÁCH: Task 5 / Task 8 (FE-ADMIN-02).
 * Wiring PostgreSQL bền vững (V013__systemadmin.sql) cho toàn bộ 7 repository của system-admin
 * khi có JdbcTemplate; tự động seed dữ liệu khởi tạo preview theo ID còn thiếu (giữ nguyên dữ liệu sau restart).
 */
@Configuration(proxyBeanMethods = false)
@Profile("!platform")
public class PreviewSystemAdminConfiguration {

    @Bean
    SystemConfigurationRepository previewSystemConfigRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcSystemConfigurationRepository(jdbc) : new InMemorySystemConfigurationRepository();
    }

    @Bean
    FactoryRepository previewFactoryRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcFactoryRepository(jdbc) : new InMemoryFactoryRepository();
    }

    @Bean
    GateRepository previewGateRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcGateRepository(jdbc) : new InMemoryGateRepository();
    }

    @Bean
    ShiftRepository previewShiftRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcShiftRepository(jdbc) : new InMemoryShiftRepository();
    }

    @Bean
    HolidayRepository previewHolidayRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcHolidayRepository(jdbc) : new InMemoryHolidayRepository();
    }

    @Bean
    DataSubjectRequestRepository previewDsrRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcDataSubjectRequestRepository(jdbc) : new InMemoryDataSubjectRequestRepository();
    }

    @Bean
    DeviceStatusRepository previewDeviceStatusRepo(@Autowired(required = false) JdbcTemplate jdbc) {
        return jdbc != null ? new JdbcDeviceStatusRepository(jdbc) : new InMemoryDeviceStatusRepository();
    }

    @Bean
    @Profile("integration-preview")
    @Order(5) // Mục 6: seed factory/gate master trước PreviewSeed (Order 10) vì FK employees.factory_id
    ApplicationRunner seedSystemAdminPreviewIfEmpty(
            FactoryRepository factoryRepo,
            GateRepository gateRepo,
            ShiftRepository shiftRepo,
            HolidayRepository holidayRepo,
            SystemConfigurationRepository configRepo,
            DeviceStatusRepository deviceRepo,
            DataSubjectRequestRepository dsrRepo
    ) {
        return args -> {
            // Seed theo ID còn thiếu, không chỉ khi bảng trống: migration V016/V017
            // đã tạo sẵn cổng kiosk + factory mồ côi …0023 trên DB mới, nên kiểm tra
            // "bảng trống" sẽ bỏ qua factory …0024 và seed ca của nó vỡ FK
            // fk_admin_shifts_factory. Dòng đã tồn tại (kể cả quản trị đã sửa) giữ nguyên.
            new InMemoryFactoryRepository().findAll().forEach(f -> {
                if (factoryRepo.findById(f.id()).isEmpty()) factoryRepo.save(f);
            });
            new InMemoryGateRepository().findAll().forEach(g -> {
                if (gateRepo.findById(g.id()).isEmpty()) gateRepo.save(g);
            });
            new InMemoryShiftRepository().findAll().forEach(s -> {
                if (shiftRepo.findById(s.id()).isEmpty()) shiftRepo.save(s);
            });
            new InMemoryHolidayRepository().findAll().forEach(h -> {
                if (holidayRepo.findById(h.id()).isEmpty()) holidayRepo.save(h);
            });
            new InMemorySystemConfigurationRepository().findAll().forEach(c -> {
                if (configRepo.findById(c.key()).isEmpty()) configRepo.save(c);
            });
            new InMemoryDeviceStatusRepository().findAll().forEach(d -> {
                if (deviceRepo.findById(d.deviceId()).isEmpty()) deviceRepo.save(d);
            });
            new InMemoryDataSubjectRequestRepository().findAll().forEach(r -> {
                if (dsrRepo.findById(r.id()).isEmpty()) dsrRepo.save(r);
            });
        };
    }

    @Bean
    Administration previewAdministration(
            SystemConfigurationRepository configRepo,
            FactoryRepository factoryRepo,
            ShiftRepository shiftRepo,
            HolidayRepository holidayRepo,
            DataSubjectRequestRepository dsrRepo,
            DeviceStatusRepository deviceRepo,
            GateRepository gateRepo,
            org.springframework.beans.factory.ObjectProvider<java.time.Clock> clock
    ) {
        return new AdministrationService(
                configRepo,
                factoryRepo,
                shiftRepo,
                holidayRepo,
                dsrRepo,
                deviceRepo,
                gateRepo,
                clock.getIfAvailable(java.time.Clock::systemUTC)
        );
    }

    @Bean
    GateManagement previewGateManagement(
            GateRepository gateRepo,
            FactoryRepository factoryRepo,
            DeviceStatusRepository deviceRepo
    ) {
        return new GateConfigurationService(gateRepo, factoryRepo, deviceRepo);
    }

    /** Sơ tán chỉ bấm nút: audit bền + trạng thái DB V022 khi có JDBC. */
    @Bean
    EvacuationManagement evacuationManagement(
            GateManagement gateManagement,
            org.springframework.beans.factory.ObjectProvider<vn.tmc.central.audit.api.SecurityAuditPort> audit,
            org.springframework.beans.factory.ObjectProvider<JdbcTemplate> jdbc,
            org.springframework.beans.factory.ObjectProvider<java.time.Clock> clock
    ) {
        return new EvacuationService(gateManagement,
                audit.getIfAvailable(vn.tmc.central.audit.api.SecurityAuditPort::noop),
                jdbc.getIfAvailable(),
                clock.getIfAvailable(java.time.Clock::systemUTC));
    }
}
