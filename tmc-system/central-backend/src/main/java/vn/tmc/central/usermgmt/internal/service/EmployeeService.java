package vn.tmc.central.usermgmt.internal.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.tmc.central.audit.api.AuditEvent;
import vn.tmc.central.audit.api.SecurityAuditPort;
import vn.tmc.central.usermgmt.api.*;
import vn.tmc.central.usermgmt.internal.model.Department;
import vn.tmc.central.usermgmt.internal.model.Employee;
import vn.tmc.central.usermgmt.internal.model.EmployeeRevocationOutboxEntry;
import vn.tmc.central.usermgmt.internal.model.PolicyAssignment;
import vn.tmc.central.usermgmt.internal.model.UserAccount;
import vn.tmc.central.usermgmt.internal.repository.DepartmentRepository;
import vn.tmc.central.usermgmt.internal.repository.EmployeeRepository;
import vn.tmc.central.usermgmt.internal.repository.EmployeeRevocationOutboxRepository;
import vn.tmc.central.usermgmt.internal.repository.PolicyAssignmentRepository;
import vn.tmc.central.usermgmt.internal.repository.UserAccountRepository;

import java.util.*;
import java.util.stream.Collectors;

/**
 * PHỤ TRÁCH: Task 1.
 * Triển khai đầy đủ các nghiệp vụ quản lý nhân viên, chính sách, phòng ban, tài khoản.
 * Theo CONTRACT-V1.md §4, §10.
 */
@Service
@org.springframework.context.annotation.Profile("!platform")
@Transactional
public class EmployeeService implements EmployeeManagement {

    private static final Set<String> VALID_SCOPES = Set.of(
            ActorContext.SCOPE_SELF,
            ActorContext.SCOPE_DEPARTMENT,
            ActorContext.SCOPE_FACTORY,
            ActorContext.SCOPE_GLOBAL
    );

    private final EmployeeRepository employeeRepository;
    private final PolicyAssignmentRepository policyAssignmentRepository;
    private final DepartmentRepository departmentRepository;
    private final UserAccountRepository userAccountRepository;
    private final PasswordEncoder passwordEncoder;
    private final Authentication authentication;
    private final EmployeeRevocationOutboxRepository revocationOutboxRepository;
    /** Mục 7: audit đổi quyền/tài khoản/policy, cùng transaction với thay đổi. */
    private SecurityAuditPort audit = SecurityAuditPort.noop();

    @Autowired(required = false)
    public void setSecurityAuditPort(SecurityAuditPort audit) {
        if (audit != null) this.audit = audit;
    }

    /**
     * Kiểm tra gate/shift gán cho nhân viên có thật trong danh mục
     * admin_gates/admin_shifts, đang active và cùng nhà máy. Chỉ bật khi có
     * JdbcTemplate (runtime thật); unit test in-memory không có DB thì bỏ qua
     * thay vì bịa danh mục. FK ở DB vẫn là lưới cuối (trước đây shiftId lạ
     * lọt xuống FK và thành lỗi 500 thay vì 400 rõ ràng).
     */
    private org.springframework.jdbc.core.JdbcTemplate masterDataJdbc;

    @Autowired(required = false)
    public void setMasterDataJdbcTemplate(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.masterDataJdbc = jdbc;
    }

    private Employee resolveEmployee(String idOrCode) {
        if (idOrCode == null || idOrCode.isBlank()) {
            throw new EmployeeNotFoundException(String.valueOf(idOrCode));
        }
        String key = idOrCode.trim();
        return employeeRepository.findById(key)
                .or(() -> employeeRepository.findByEmployeeCode(key))
                .orElseThrow(() -> new EmployeeNotFoundException(key));
    }

    private void validatePolicyCatalog(Employee employee, List<EmployeePolicy.Assignment> assignments) {
        if (masterDataJdbc == null) return;
        for (EmployeePolicy.Assignment a : assignments) {
            for (String gateId : a.gateIds()) {
                Integer n = masterDataJdbc.queryForObject(
                        "SELECT COUNT(*) FROM admin_gates WHERE id = ? AND factory_id = ? AND status = 'ACTIVE'",
                        Integer.class, gateId == null ? null : gateId.trim(), employee.getFactoryId());
                if (n == null || n == 0) {
                    throw new IllegalArgumentException(
                            "gateId không thuộc danh mục cổng active của nhà máy nhân viên: " + gateId);
                }
            }
            for (String shiftId : a.shiftIds()) {
                Integer n = masterDataJdbc.queryForObject(
                        "SELECT COUNT(*) FROM admin_shifts WHERE id = ? AND factory_id = ? AND active = TRUE",
                        Integer.class, shiftId == null ? null : shiftId.trim(), employee.getFactoryId());
                if (n == null || n == 0) {
                    throw new IllegalArgumentException(
                            "shiftId không thuộc danh mục ca active của nhà máy nhân viên: " + shiftId);
                }
            }
        }
    }

    public EmployeeService(EmployeeRepository employeeRepository,
                           PolicyAssignmentRepository policyAssignmentRepository,
                           DepartmentRepository departmentRepository,
                           UserAccountRepository userAccountRepository,
                           PasswordEncoder passwordEncoder) {
        this(employeeRepository, policyAssignmentRepository, departmentRepository,
                userAccountRepository, passwordEncoder, null, null);
    }

    public EmployeeService(EmployeeRepository employeeRepository,
                           PolicyAssignmentRepository policyAssignmentRepository,
                           DepartmentRepository departmentRepository,
                           UserAccountRepository userAccountRepository,
                           PasswordEncoder passwordEncoder,
                           Authentication authentication) {
        this(employeeRepository, policyAssignmentRepository, departmentRepository,
                userAccountRepository, passwordEncoder, authentication, null);
    }

    @Autowired
    public EmployeeService(EmployeeRepository employeeRepository,
                           PolicyAssignmentRepository policyAssignmentRepository,
                           DepartmentRepository departmentRepository,
                           UserAccountRepository userAccountRepository,
                           PasswordEncoder passwordEncoder,
                           @Autowired(required = false) Authentication authentication,
                           @Autowired(required = false) EmployeeRevocationOutboxRepository revocationOutboxRepository) {
        this.employeeRepository = Objects.requireNonNull(employeeRepository);
        this.policyAssignmentRepository = Objects.requireNonNull(policyAssignmentRepository);
        this.departmentRepository = Objects.requireNonNull(departmentRepository);
        this.userAccountRepository = Objects.requireNonNull(userAccountRepository);
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder);
        this.authentication = authentication;
        this.revocationOutboxRepository = revocationOutboxRepository;
    }

    // ─────────────────────────── Employees ────────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EmployeeView> listEmployees(ActorContext actor, String factoryId, String departmentId, Boolean active, int page, int size) {
        validatePaging(page, size);
        requireEmployeeRead(actor);
        validateScope(actor, factoryId, departmentId);

        if (ActorContext.SCOPE_SELF.equals(actor.scope())) {
            if (actor.employeeId() == null || actor.employeeId().isBlank()) {
                return new PageResponse<>(List.of(), page, size, 0);
            }
            if (page > 0) {
                return new PageResponse<>(List.of(), page, size, 0);
            }
            Optional<Employee> selfOpt = employeeRepository.findById(actor.employeeId());
            List<EmployeeView> selfItems = selfOpt.stream()
                    .filter(e -> factoryId == null || factoryId.isBlank() || factoryId.equals(e.getFactoryId()))
                    .filter(e -> departmentId == null || departmentId.isBlank() || departmentId.equals(e.getDepartmentId()))
                    .filter(e -> active == null || e.isActive() == active)
                    .map(Employee::toView)
                    .toList();
            return new PageResponse<>(selfItems, page, size, selfItems.size());
        }

        // Lọc scope TRƯỚC phân trang: totalElements không được lộ số lượng
        // nhân viên ngoài scope, và trang không bị hụt do lọc sau khi cắt trang.
        List<Employee> candidates = (factoryId != null && !factoryId.isBlank())
                ? employeeRepository.findByFactoryId(factoryId)
                : employeeRepository.findAll();
        List<EmployeeView> filtered = candidates.stream()
                .filter(e -> isEmployeeVisible(actor, e))
                .filter(e -> departmentId == null || departmentId.isBlank() || departmentId.equals(e.getDepartmentId()))
                .filter(e -> active == null || e.isActive() == active)
                .map(Employee::toView)
                .collect(Collectors.toList());
        return paginate(filtered, page, size);
    }

    @Override
    @Transactional(readOnly = true)
    public EmployeeView getEmployee(ActorContext actor, String id) {
        requireEmployeeRead(actor);
        Employee employee = employeeRepository.findById(id)
                .orElseThrow(() -> new EmployeeNotFoundException(id));

        if (!isEmployeeVisible(actor, employee)) {
            // Worker 3: ngoài scope == không tồn tại (404), chống existence oracle.
            throw new EmployeeNotFoundException(id);
        }
        return employee.toView();
    }

    @Override
    public EmployeeView createEmployee(ActorContext actor, CreateEmployeeCommand cmd) {
        requirePermission(actor, "employee.manage");
        Objects.requireNonNull(cmd, "cmd required");
        validateEmployeeFields(cmd.employeeCode(), cmd.displayName());
        validateFactoryMutationScope(actor, cmd.factoryId());
        validateDepartmentAssignment(actor, cmd.factoryId(), cmd.departmentId());

        String code = cmd.employeeCode().trim();
        if (employeeRepository.existsByEmployeeCode(code)) {
            throw new IllegalArgumentException("Mã nhân viên đã tồn tại: " + code);
        }

        Employee employee = new Employee(
                code,
                cmd.displayName().trim(),
                cmd.factoryId().trim(),
                cmd.departmentId() != null && !cmd.departmentId().isBlank() ? cmd.departmentId().trim() : null,
                cmd.active()
        );

        employeeRepository.save(employee);
        return employee.toView();
    }

    @Override
    public EmployeeView updateEmployee(ActorContext actor, String id, UpdateEmployeeCommand cmd) {
        requirePermission(actor, "employee.manage");
        Objects.requireNonNull(cmd, "cmd required");
        validateEmployeeFields(cmd.employeeCode(), cmd.displayName());

        Employee employee = employeeRepository.findById(id)
                .orElseThrow(() -> new EmployeeNotFoundException(id));
        if (!isEmployeeVisible(actor, employee)) {
            throw new EmployeeNotFoundException(id);
        }
        validateFactoryMutationScope(actor, employee.getFactoryId());
        validateFactoryMutationScope(actor, cmd.factoryId());
        validateDepartmentAssignment(actor, cmd.factoryId(), cmd.departmentId());

        boolean wasActive = employee.isActive();
        employee.update(
                cmd.employeeCode().trim(),
                cmd.displayName().trim(),
                cmd.factoryId().trim(),
                cmd.departmentId() != null && !cmd.departmentId().isBlank() ? cmd.departmentId().trim() : null,
                cmd.active(),
                cmd.version()
        );

        employeeRepository.save(employee);
        if (!cmd.active()) {
            if (wasActive && revocationOutboxRepository != null) {
                revocationOutboxRepository.save(new EmployeeRevocationOutboxEntry(
                        id, actor != null ? actor.userId() : null));
            }
            if (authentication != null) {
                userAccountRepository.findByEmployeeId(id)
                        .ifPresent(acc -> authentication.revokeSessionsForUser(acc.getId()));
            }
        }
        return employee.toView();
    }

    @Override
    public ImportResult importEmployees(ActorContext actor, List<EmployeeImportItem> records) {
        requirePermission(actor, "employee.manage");
        if (records == null || records.isEmpty()) {
            return new ImportResult(List.of());
        }
        if (records.size() > 100) {
            throw new IllegalArgumentException("Số lượng bản ghi import tối đa là 100.");
        }

        List<ImportResult.ImportItemResult> results = new ArrayList<>();
        for (EmployeeImportItem item : records) {
            if (item.employeeCode() == null || item.employeeCode().isBlank() || item.employeeCode().trim().length() > 64) {
                results.add(new ImportResult.ImportItemResult("", "REJECTED", "INVALID_EMPLOYEE_CODE"));
                continue;
            }
            if (!vn.tmc.central.validation.DisplayTextValidator.isSafeName(item.displayName(), 200)) {
                results.add(new ImportResult.ImportItemResult(item.employeeCode().trim(), "REJECTED", "INVALID_DISPLAY_NAME"));
                continue;
            }
            if (item.factoryId() == null || item.factoryId().isBlank()) {
                results.add(new ImportResult.ImportItemResult(item.employeeCode().trim(), "REJECTED", "MISSING_FACTORY_ID"));
                continue;
            }
            if (!isImportItemInScope(actor, item)) {
                results.add(new ImportResult.ImportItemResult(item.employeeCode().trim(), "REJECTED", "SCOPE_MISMATCH"));
                continue;
            }

            String code = item.employeeCode().trim();
            Optional<Employee> existingOpt = employeeRepository.findByEmployeeCode(code);
            // Không cho chiếm/sửa hồ sơ nhân viên nhà máy/phòng ban khác qua import trùng mã.
            if (existingOpt.isPresent() && !ActorContext.SCOPE_GLOBAL.equals(actor.scope())
                    && !isEmployeeVisible(actor, existingOpt.get())) {
                results.add(new ImportResult.ImportItemResult(code, "REJECTED", "SCOPE_MISMATCH"));
                continue;
            }
            if (existingOpt.isEmpty()) {
                Employee newEmp = new Employee(
                        code,
                        item.displayName().trim(),
                        item.factoryId().trim(),
                        item.departmentId(),
                        item.active()
                );
                employeeRepository.save(newEmp);
                results.add(new ImportResult.ImportItemResult(code, "CREATED", null));
            } else {
                Employee existing = existingOpt.get();
                if (item.sourceUpdatedAt() != null && existing.getUpdatedAt() != null
                        && !item.sourceUpdatedAt().isAfter(existing.getUpdatedAt())) {
                    results.add(new ImportResult.ImportItemResult(code, "UNCHANGED", null));
                    continue;
                }
                boolean changed = !Objects.equals(existing.getDisplayName(), item.displayName().trim())
                        || !Objects.equals(existing.getFactoryId(), item.factoryId().trim())
                        || !Objects.equals(existing.getDepartmentId(), item.departmentId())
                        || existing.isActive() != item.active();

                if (changed) {
                    boolean wasActive = existing.isActive();
                    existing.update(code, item.displayName().trim(), item.factoryId().trim(), item.departmentId(), item.active(), existing.getVersion());
                    employeeRepository.save(existing);
                    if (!item.active()) {
                        if (wasActive && revocationOutboxRepository != null) {
                            revocationOutboxRepository.save(new EmployeeRevocationOutboxEntry(
                                    existing.getId(), actor != null ? actor.userId() : null));
                        }
                        if (authentication != null) {
                            userAccountRepository.findByEmployeeId(existing.getId())
                                    .ifPresent(acc -> authentication.revokeSessionsForUser(acc.getId()));
                        }
                    }
                    results.add(new ImportResult.ImportItemResult(code, "UPDATED", null));
                } else {
                    results.add(new ImportResult.ImportItemResult(code, "UNCHANGED", null));
                }
            }
        }

        return new ImportResult(results);
    }

    // ─────────────────────────── Access Policy ────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public EmployeePolicy getAccessPolicy(ActorContext actor, String employeeId) {
        requireValidActor(actor);
        // Chấp nhận cả UUID lẫn employeeCode (gọi bằng mã TEST-EMP trước đây 404).
        // Ngoài scope vẫn trả NotFound như bản hiện tại để không lộ tồn tại.
        Employee employee;
        if (ActorContext.SCOPE_SELF.equals(actor.scope())) {
            if (!actor.hasPermission("employee.self")) {
                throw new ForbiddenException("Không có quyền xem access policy của người khác.");
            }
            try {
                employee = resolveEmployee(employeeId);
            } catch (EmployeeNotFoundException notFound) {
                throw new ForbiddenException("Không có quyền xem access policy của người khác.");
            }
            if (!employee.getId().equals(actor.employeeId())) {
                throw new ForbiddenException("Không có quyền xem access policy của người khác.");
            }
        } else {
            if (!actor.hasPermission("access-policy.manage")) {
                throw new ForbiddenException("Thao tác yêu cầu quyền: access-policy.manage");
            }
            employee = resolveEmployee(employeeId);
            if (!isEmployeeVisible(actor, employee)) {
                throw new EmployeeNotFoundException(employeeId);
            }
        }
        String resolvedEmployeeId = employee.getId();
        List<PolicyAssignment> list = policyAssignmentRepository.findByEmployeeId(resolvedEmployeeId);
        int version = list.stream().mapToInt(PolicyAssignment::getVersion).max().orElse(1);
        List<EmployeePolicy.Assignment> assignments = list.stream()
                .map(PolicyAssignment::toAssignment)
                .collect(Collectors.toList());
        return new EmployeePolicy(resolvedEmployeeId, assignments, version);
    }

    @Override
    public EmployeePolicy updateAccessPolicy(ActorContext actor, String employeeId, UpdatePolicyCommand cmd) {
        requirePermission(actor, "access-policy.manage");
        Objects.requireNonNull(cmd, "cmd required");
        if (cmd.assignments() == null) {
            throw new IllegalArgumentException("assignments bắt buộc");
        }
        for (EmployeePolicy.Assignment assignment : cmd.assignments()) {
            if (assignment == null || assignment.gateIds() == null || assignment.gateIds().isEmpty()
                    || assignment.shiftIds() == null || assignment.shiftIds().isEmpty()
                    || assignment.validFrom() == null) {
                throw new IllegalArgumentException("Mỗi assignment phải có ít nhất 1 gateId, 1 shiftId và validFrom");
            }
            if (assignment.validUntil() != null && !assignment.validUntil().isAfter(assignment.validFrom())) {
                throw new IllegalArgumentException("validUntil phải sau validFrom");
            }
        }
        Employee policyEmployee = resolveEmployee(employeeId);
        String resolvedEmployeeId = policyEmployee.getId();
        if (!isEmployeeVisible(actor, policyEmployee)) {
            throw new EmployeeNotFoundException(employeeId);
        }
        validateFactoryMutationScope(actor, policyEmployee.getFactoryId());
        validatePolicyCatalog(policyEmployee, cmd.assignments());

        List<PolicyAssignment> existing = policyAssignmentRepository.findByEmployeeId(resolvedEmployeeId);
        int currentVersion = existing.stream().mapToInt(PolicyAssignment::getVersion).max().orElse(1);
        if (!existing.isEmpty() && currentVersion != cmd.version()) {
            throw new VersionConflictException(cmd.version(), currentVersion);
        }

        policyAssignmentRepository.deleteByEmployeeId(resolvedEmployeeId);

        int newVersion = cmd.version() + 1;
        List<PolicyAssignment> entities = cmd.assignments().stream()
                .map(a -> new PolicyAssignment(resolvedEmployeeId, a.gateIds(), a.shiftIds(), a.validFrom(), a.validUntil(), newVersion))
                .collect(Collectors.toList());

        policyAssignmentRepository.saveAll(entities);
        audit.record(AuditEvent.of(actor.userId(), policyEmployee.getFactoryId(),
                "ACCESS_POLICY_UPDATED", "EMPLOYEE", resolvedEmployeeId,
                AuditEvent.Result.SUCCESS,
                "assignments=" + cmd.assignments().size() + " version=" + newVersion)
                .withEmployee(resolvedEmployeeId, policyEmployee.getDepartmentId()));

        return new EmployeePolicy(resolvedEmployeeId, cmd.assignments(), newVersion);
    }

    // ─────────────────────────── Departments ──────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public PageResponse<DepartmentView> listDepartments(ActorContext actor, String factoryId, int page, int size) {
        validatePaging(page, size);
        requireEmployeeRead(actor);
        validateScope(actor, factoryId, null);
        List<Department> candidates = (factoryId != null && !factoryId.isBlank())
                ? departmentRepository.findByFactoryId(factoryId)
                : departmentRepository.findAll();
        List<DepartmentView> filtered = candidates.stream()
                .filter(d -> isDepartmentVisible(actor, d))
                .map(Department::toView)
                .collect(Collectors.toList());
        return paginate(filtered, page, size);
    }

    @Override
    @Transactional(readOnly = true)
    public DepartmentView getDepartment(ActorContext actor, String id) {
        requireEmployeeRead(actor);
        Department dept = departmentRepository.findById(id)
                .orElseThrow(() -> new EmployeeNotFoundException("Không tìm thấy phòng ban: " + id));
        if (!isDepartmentVisible(actor, dept)) {
            throw new EmployeeNotFoundException("Không tìm thấy phòng ban: " + id);
        }
        return dept.toView();
    }

    @Override
    public DepartmentView createDepartment(ActorContext actor, CreateDepartmentCommand cmd) {
        requirePermission(actor, "employee.manage");
        requireFactoryOrGlobalScope(actor, "tạo phòng ban");
        validateFactoryMutationScope(actor, cmd.factoryId());
        String safeName = vn.tmc.central.validation.DisplayTextValidator.requireSafeName("name", cmd.name(), 200);
        Department dept = new Department(cmd.factoryId().trim(), safeName);
        departmentRepository.save(dept);
        return dept.toView();
    }

    @Override
    public DepartmentView updateDepartment(ActorContext actor, String id, UpdateDepartmentCommand cmd) {
        requirePermission(actor, "employee.manage");
        requireFactoryOrGlobalScope(actor, "sửa phòng ban");
        Department dept = departmentRepository.findById(id)
                .orElseThrow(() -> new EmployeeNotFoundException("Không tìm thấy phòng ban: " + id));
        if (!isDepartmentVisible(actor, dept)) {
            throw new EmployeeNotFoundException("Không tìm thấy phòng ban: " + id);
        }
        validateFactoryMutationScope(actor, dept.getFactoryId());

        dept.update(vn.tmc.central.validation.DisplayTextValidator.requireSafeName("name", cmd.name(), 200), cmd.version());
        departmentRepository.save(dept);
        return dept.toView();
    }

    // ─────────────────────────── Accounts ─────────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public PageResponse<AccountView> listAccounts(ActorContext actor, int page, int size) {
        validatePaging(page, size);
        requirePermission(actor, "system.manage");
        requireValidActor(actor);
        List<AccountView> filtered = userAccountRepository.findAll().stream()
                .filter(a -> isAccountVisible(actor, a))
                .map(UserAccount::toView)
                .collect(Collectors.toList());
        return paginate(filtered, page, size);
    }

    @Override
    @Transactional(readOnly = true)
    public AccountView getAccount(ActorContext actor, String id) {
        requirePermission(actor, "system.manage");
        requireValidActor(actor);
        UserAccount account = userAccountRepository.findById(id)
                .orElseThrow(() -> new EmployeeNotFoundException("Không tìm thấy tài khoản: " + id));
        if (!isAccountVisible(actor, account)) {
            throw new EmployeeNotFoundException("Không tìm thấy tài khoản: " + id);
        }
        return account.toView();
    }

    @Override
    public AccountView createAccount(ActorContext actor, CreateAccountCommand cmd) {
        requirePermission(actor, "system.manage");
        Objects.requireNonNull(cmd, "cmd required");
        String username = cmd.username() == null ? "" : cmd.username().trim();
        if (username.length() < 3 || username.length() > 64) {
            throw new IllegalArgumentException("username phải dài từ 3 đến 64 ký tự.");
        }
        if (cmd.initialPassword() == null || cmd.initialPassword().length() < 12 || cmd.initialPassword().length() > 128) {
            throw new IllegalArgumentException("initialPassword phải dài từ 12 đến 128 ký tự.");
        }
        String scope = validateAccountScope(actor, cmd.scope());
        validateAccountGrant(actor, cmd.roles(), cmd.factoryIds(), cmd.departmentIds(), scope, cmd.employeeId(), List.of());

        if (userAccountRepository.existsByUsername(username) || userAccountRepository.existsByUsernameIgnoreCase(username)) {
            throw new IllegalArgumentException("Username đã tồn tại: " + username);
        }

        String hash = passwordEncoder.encode(cmd.initialPassword());
        UserAccount account = new UserAccount(
                username,
                hash,
                cmd.employeeId(),
                cmd.roles(),
                cmd.factoryIds(),
                cmd.departmentIds(),
                scope
        );

        userAccountRepository.save(account);
        // Mục 7: audit tạo tài khoản, chỉ roles/scope, không mật khẩu/hash.
        audit.record(AuditEvent.of(actor.userId(),
                cmd.factoryIds() == null || cmd.factoryIds().isEmpty() ? null : cmd.factoryIds().get(0),
                "ACCOUNT_CREATED", "ACCOUNT", account.getId(),
                AuditEvent.Result.SUCCESS,
                "username=" + username + " roles=" + cmd.roles() + " scope=" + scope)
                .withEmployee(cmd.employeeId(), null));
        return account.toView();
    }

    @Override
    public AccountView updateAccount(ActorContext actor, String id, UpdateAccountCommand cmd) {
        requirePermission(actor, "system.manage");
        Objects.requireNonNull(cmd, "cmd required");
        requireValidActor(actor);
        UserAccount account = userAccountRepository.findById(id)
                .orElseThrow(() -> new EmployeeNotFoundException("Không tìm thấy tài khoản: " + id));
        if (!isAccountVisible(actor, account)) {
            throw new EmployeeNotFoundException("Không tìm thấy tài khoản: " + id);
        }
        String scope = cmd.scope() != null ? validateAccountScope(actor, cmd.scope()) : null;
        // Validate trên giá trị hiệu lực sau cập nhật (null = giữ nguyên),
        // để không lách qua việc chỉ gửi một phần trường.
        validateAccountGrant(actor,
                cmd.roles() != null ? cmd.roles() : account.getRoles(),
                cmd.factoryIds() != null ? cmd.factoryIds() : account.getFactoryIds(),
                cmd.departmentIds() != null ? cmd.departmentIds() : account.getDepartmentIds(),
                scope != null ? scope : account.getScope(),
                account.getEmployeeId(), account.getRoles());

        String before = "roles=" + account.getRoles() + " scope=" + account.getScope()
                + " active=" + account.isActive();
        account.update(cmd.roles(), cmd.factoryIds(), cmd.departmentIds(), scope, cmd.active(), cmd.version());
        userAccountRepository.save(account);
        // Mục 7: audit đổi quyền/tài khoản với trạng thái trước -> sau.
        audit.record(AuditEvent.of(actor.userId(),
                account.getFactoryIds().isEmpty() ? null : account.getFactoryIds().get(0),
                "ACCOUNT_UPDATED", "ACCOUNT", account.getId(),
                AuditEvent.Result.SUCCESS,
                before + " -> roles=" + account.getRoles() + " scope=" + account.getScope()
                        + " active=" + account.isActive())
                .withEmployee(account.getEmployeeId(), null));
        if (authentication != null) {
            authentication.revokeSessionsForUser(id);
        }
        return account.toView();
    }

    // ─────────────────────────── Scope & Permission Helpers ───────────────────

    private static void validatePaging(int page, int size) {
        vn.tmc.contracts.Pagination.validate(page, size);
    }

    private static void validateEmployeeFields(String employeeCode, String displayName) {
        if (employeeCode == null || employeeCode.isBlank() || employeeCode.trim().length() > 64) {
            throw new IllegalArgumentException("employeeCode phải dài từ 1 đến 64 ký tự.");
        }
        // Chặn HTML/script trong tên hiển thị, nêu rõ field displayName.
        vn.tmc.central.validation.DisplayTextValidator.requireSafeName("displayName", displayName, 200);
        if (employeeCode != null && vn.tmc.central.validation.DisplayTextValidator.containsMarkup(employeeCode)) {
            throw new IllegalArgumentException("employeeCode không được chứa ký tự < hoặc > hay nội dung HTML/script.");
        }
    }

    private static String validateAccountScope(ActorContext actor, String scope) {
        String resolved = (scope == null || scope.isBlank()) ? ActorContext.SCOPE_SELF : scope.trim();
        if (!VALID_SCOPES.contains(resolved)) {
            throw new IllegalArgumentException("scope không hợp lệ: " + resolved);
        }
        if (actor == null || scopeRank(resolved) > scopeRank(actor.scope())) {
            throw new ForbiddenException("Không được cấp scope cao hơn phạm vi của chính bạn: " + resolved);
        }
        return resolved;
    }

    /** Thứ bậc scope: SELF < DEPARTMENT < FACTORY < GLOBAL; scope lạ = -1 (fail closed). */
    private static int scopeRank(String scope) {
        if (scope == null) return -1;
        return switch (scope) {
            case ActorContext.SCOPE_SELF -> 0;
            case ActorContext.SCOPE_DEPARTMENT -> 1;
            case ActorContext.SCOPE_FACTORY -> 2;
            case ActorContext.SCOPE_GLOBAL -> 3;
            default -> -1;
        };
    }

    private void requirePermission(ActorContext actor, String perm) {
        if (actor == null || actor.isAuditor() || !actor.permissions().contains(perm)) {
            throw new ForbiddenException("Thao tác yêu cầu quyền: " + perm);
        }
    }

    /** Actor phải có scope hợp lệ; FACTORY/DEPARTMENT chưa gán phạm vi thì fail closed. */
    private static void requireValidActor(ActorContext actor) {
        if (actor == null || scopeRank(actor.scope()) < 0) {
            throw new ForbiddenException("Thiếu ngữ cảnh phân quyền hợp lệ.");
        }
        if (ActorContext.SCOPE_FACTORY.equals(actor.scope()) && actor.factoryIds().isEmpty()) {
            throw new ForbiddenException("Tài khoản FACTORY chưa được gán nhà máy.");
        }
        if (ActorContext.SCOPE_DEPARTMENT.equals(actor.scope()) && actor.departmentIds().isEmpty()) {
            throw new ForbiddenException("Tài khoản DEPARTMENT chưa được gán phòng ban.");
        }
    }

    /**
     * Đọc hồ sơ nhân viên/phòng ban cần employee.read (hoặc employee.manage/
     * system.manage bao hàm). Riêng SELF chỉ cần employee.self và vẫn bị
     * giới hạn ở hồ sơ của chính mình bởi isEmployeeVisible/isDepartmentVisible.
     */
    private static void requireEmployeeRead(ActorContext actor) {
        requireValidActor(actor);
        if (actor.hasPermission("employee.read") || actor.hasPermission("employee.manage")
                || actor.hasPermission("system.manage")) {
            return;
        }
        if (ActorContext.SCOPE_SELF.equals(actor.scope()) && actor.hasPermission("employee.self")) {
            return;
        }
        throw new ForbiddenException("Thao tác yêu cầu quyền: employee.read");
    }

    private static void requireFactoryOrGlobalScope(ActorContext actor, String action) {
        requireValidActor(actor);
        if (!ActorContext.SCOPE_GLOBAL.equals(actor.scope())
                && !ActorContext.SCOPE_FACTORY.equals(actor.scope())) {
            throw new ForbiddenException("Chỉ tài khoản FACTORY/GLOBAL mới được " + action + ".");
        }
    }

    private void validateFactoryMutationScope(ActorContext actor, String factoryId) {
        requireValidActor(actor);
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return;
        }
        if (factoryId == null || !actor.factoryIds().contains(factoryId.trim())) {
            throw new ForbiddenException("Không có quyền thao tác ngoài phạm vi nhà máy được gán.");
        }
    }

    /**
     * Gán phòng ban cho nhân viên: DEPARTMENT actor chỉ gán vào phòng ban của
     * mình; FACTORY actor chỉ gán phòng ban thuộc nhà máy được gán (và phải
     * khớp nhà máy của nhân viên). Actor không-GLOBAL phải chứng minh được
     * phòng ban tồn tại trong scope — không tồn tại/không tra được = chặn.
     */
    private void validateDepartmentAssignment(ActorContext actor, String factoryId, String departmentId) {
        requireValidActor(actor);
        boolean hasDept = departmentId != null && !departmentId.isBlank();
        if (ActorContext.SCOPE_DEPARTMENT.equals(actor.scope())) {
            if (!hasDept || !actor.departmentIds().contains(departmentId.trim())) {
                throw new ForbiddenException("Chỉ được gán nhân viên vào phòng ban được giao.");
            }
        }
        if (!hasDept || ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return;
        }
        Department dept = departmentRepository.findById(departmentId.trim())
                .orElseThrow(() -> new ForbiddenException("Phòng ban nằm ngoài phạm vi quản lý."));
        if (factoryId == null || !dept.getFactoryId().equals(factoryId.trim())
                || !actor.factoryIds().contains(dept.getFactoryId())) {
            throw new ForbiddenException("Phòng ban không thuộc nhà máy được gán.");
        }
    }

    private boolean isImportItemInScope(ActorContext actor, EmployeeImportItem item) {
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return true;
        }
        if (ActorContext.SCOPE_FACTORY.equals(actor.scope())) {
            if (!actor.factoryIds().contains(item.factoryId().trim())) {
                return false;
            }
        } else if (ActorContext.SCOPE_DEPARTMENT.equals(actor.scope())) {
            if (item.departmentId() == null || !actor.departmentIds().contains(item.departmentId().trim())) {
                return false;
            }
            if (!actor.factoryIds().isEmpty() && !actor.factoryIds().contains(item.factoryId().trim())) {
                return false;
            }
        } else {
            return false;
        }
        try {
            validateDepartmentAssignment(actor, item.factoryId(), item.departmentId());
            return true;
        } catch (ForbiddenException e) {
            return false;
        }
    }

    private void validateScope(ActorContext actor, String factoryId, String departmentId) {
        requireValidActor(actor);
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return;
        }
        if (factoryId != null && !factoryId.isBlank()
                && !ActorContext.SCOPE_SELF.equals(actor.scope())
                && !actor.factoryIds().isEmpty()
                && !actor.factoryIds().contains(factoryId)) {
            throw new ForbiddenException("Không có quyền truy cập nhà máy: " + factoryId);
        }
        if (ActorContext.SCOPE_FACTORY.equals(actor.scope()) && factoryId != null && !factoryId.isBlank()
                && !actor.factoryIds().contains(factoryId)) {
            throw new ForbiddenException("Không có quyền truy cập nhà máy: " + factoryId);
        }
        if (ActorContext.SCOPE_DEPARTMENT.equals(actor.scope()) && departmentId != null && !departmentId.isBlank()) {
            if (!actor.departmentIds().contains(departmentId)) {
                throw new ForbiddenException("Không có quyền truy cập phòng ban: " + departmentId);
            }
        }
    }

    private boolean isEmployeeVisible(ActorContext actor, Employee employee) {
        if (actor == null || scopeRank(actor.scope()) < 0) {
            return false;
        }
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return true;
        }
        if (employee.getId().equals(actor.employeeId())) {
            return true;
        }
        return switch (actor.scope()) {
            case ActorContext.SCOPE_SELF -> false;
            case ActorContext.SCOPE_DEPARTMENT -> employee.getDepartmentId() != null
                    && actor.departmentIds().contains(employee.getDepartmentId())
                    && (actor.factoryIds().isEmpty() || actor.factoryIds().contains(employee.getFactoryId()));
            case ActorContext.SCOPE_FACTORY -> actor.factoryIds().contains(employee.getFactoryId());
            default -> false;
        };
    }

    private boolean isDepartmentVisible(ActorContext actor, Department dept) {
        if (actor == null || scopeRank(actor.scope()) < 0) {
            return false;
        }
        return switch (actor.scope()) {
            case ActorContext.SCOPE_GLOBAL -> true;
            case ActorContext.SCOPE_FACTORY -> actor.factoryIds().contains(dept.getFactoryId());
            case ActorContext.SCOPE_DEPARTMENT -> actor.departmentIds().contains(dept.getId())
                    && (actor.factoryIds().isEmpty() || actor.factoryIds().contains(dept.getFactoryId()));
            case ActorContext.SCOPE_SELF -> actor.departmentIds().contains(dept.getId())
                    || (actor.employeeId() != null && employeeRepository.findById(actor.employeeId())
                            .map(e -> dept.getId().equals(e.getDepartmentId())).orElse(false));
            default -> false;
        };
    }

    /**
     * Tài khoản đích có nằm trong phạm vi quản lý của actor không.
     * GLOBAL actor: tất cả. Còn lại: không bao giờ thấy/sửa tài khoản GLOBAL,
     * scope đích không cao hơn actor, factoryIds/departmentIds đích phải là
     * tập con của phạm vi actor (thiếu factoryIds thì xét qua nhân viên liên kết).
     */
    private boolean isAccountVisible(ActorContext actor, UserAccount account) {
        if (actor == null || scopeRank(actor.scope()) < 0 || scopeRank(account.getScope()) < 0) {
            return false;
        }
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return true;
        }
        if (account.getId().equals(actor.userId())) {
            return true;
        }
        if (scopeRank(account.getScope()) > scopeRank(actor.scope())) {
            return false;
        }
        // Tài khoản giữ role xuyên hệ thống chỉ GLOBAL (hoặc chính chủ) quản lý được.
        if (account.getRoles().contains(Role.ADMIN) || account.getRoles().contains(Role.EXECUTIVE)
                || account.getRoles().contains(Role.AUDITOR)) {
            return false;
        }
        if (!actor.factoryIds().containsAll(account.getFactoryIds())) {
            return false;
        }
        if (ActorContext.SCOPE_DEPARTMENT.equals(actor.scope())
                && !actor.departmentIds().containsAll(account.getDepartmentIds())) {
            return false;
        }
        if (ActorContext.SCOPE_FACTORY.equals(actor.scope())) {
            for (String deptId : account.getDepartmentIds()) {
                var dept = departmentRepository.findById(deptId);
                if (dept.isEmpty() || !actor.factoryIds().contains(dept.get().getFactoryId())) {
                    return false;
                }
            }
        }
        if (account.getFactoryIds().isEmpty() && account.getDepartmentIds().isEmpty()) {
            // Tài khoản SELF không gắn phạm vi: chỉ quản lý được nếu nhân viên
            // liên kết nằm trong scope của actor.
            if (account.getEmployeeId() == null) {
                return false;
            }
            return employeeRepository.findById(account.getEmployeeId())
                    .map(e -> isEmployeeVisible(actor, e)).orElse(false);
        }
        return true;
    }

    /**
     * Chống leo thang đặc quyền khi tạo/sửa tài khoản:
     * - scope đích không cao hơn actor (validateAccountScope đã kiểm tra);
     * - factoryIds đích ⊆ nhà máy actor, departmentIds đích phải thuộc phạm vi actor;
     * - actor không-GLOBAL chỉ cấp role mình đang có, và không bao giờ cấp
     *   ADMIN/EXECUTIVE/AUDITOR (chỉ GLOBAL mới cấp các role xuyên hệ thống);
     * - nhân viên liên kết phải nằm trong scope của actor.
     */
    private void validateAccountGrant(ActorContext actor, List<Role> roles, List<String> factoryIds,
                                      List<String> departmentIds, String scope, String employeeId,
                                      List<Role> existingRoles) {
        requireValidActor(actor);
        List<Role> safeRoles = roles == null ? List.of() : roles;
        List<String> safeFactories = factoryIds == null ? List.of() : factoryIds;
        List<String> safeDepartments = departmentIds == null ? List.of() : departmentIds;
        if (ActorContext.SCOPE_FACTORY.equals(scope) && safeFactories.isEmpty()) {
            throw new IllegalArgumentException("Tài khoản FACTORY phải được gán ít nhất một nhà máy.");
        }
        if (ActorContext.SCOPE_DEPARTMENT.equals(scope) && safeDepartments.isEmpty()) {
            throw new IllegalArgumentException("Tài khoản DEPARTMENT phải được gán ít nhất một phòng ban.");
        }
        if (ActorContext.SCOPE_GLOBAL.equals(actor.scope())) {
            return;
        }
        if (!actor.factoryIds().containsAll(safeFactories)) {
            throw new ForbiddenException("Không được cấp tài khoản cho nhà máy ngoài phạm vi được gán.");
        }
        for (String deptId : safeDepartments) {
            if (ActorContext.SCOPE_DEPARTMENT.equals(actor.scope())) {
                if (!actor.departmentIds().contains(deptId)) {
                    throw new ForbiddenException("Không được cấp tài khoản cho phòng ban ngoài phạm vi được gán.");
                }
            } else {
                var dept = departmentRepository.findById(deptId);
                if (dept.isEmpty() || !actor.factoryIds().contains(dept.get().getFactoryId())) {
                    throw new ForbiddenException("Phòng ban nằm ngoài phạm vi nhà máy được gán.");
                }
            }
        }
        for (Role role : safeRoles) {
            // Giữ nguyên role tài khoản đã có không phải cấp mới; chỉ chặn cấp thêm.
            if (existingRoles != null && existingRoles.contains(role)) {
                continue;
            }
            if (role == Role.ADMIN || role == Role.EXECUTIVE || role == Role.AUDITOR) {
                throw new ForbiddenException("Chỉ tài khoản GLOBAL mới được cấp role " + role + ".");
            }
            if (!actor.roles().contains(role)) {
                throw new ForbiddenException("Không được cấp role cao hơn quyền của chính bạn: " + role);
            }
        }
        if (employeeId != null && !employeeId.isBlank()) {
            Employee linked = employeeRepository.findById(employeeId)
                    .orElseThrow(() -> new ForbiddenException("Nhân viên liên kết nằm ngoài phạm vi quản lý."));
            if (!isEmployeeVisible(actor, linked)) {
                throw new ForbiddenException("Nhân viên liên kết nằm ngoài phạm vi quản lý.");
            }
        }
    }

    private static <T> PageResponse<T> paginate(List<T> filtered, int page, int size) {
        return new PageResponse<>(vn.tmc.contracts.Pagination.slice(filtered, page, size), page, size, filtered.size());
    }
}
