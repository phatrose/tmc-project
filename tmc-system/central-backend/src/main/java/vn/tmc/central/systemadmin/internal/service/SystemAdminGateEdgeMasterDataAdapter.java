package vn.tmc.central.systemadmin.internal.service;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.GateManagement;
import vn.tmc.central.systemadmin.api.GateView;
import vn.tmc.central.usermgmt.api.GateEdgeMasterDataPort;

import java.util.Objects;

/**
 * Adapter master data cổng/edge cho action grant: cổng phải tồn tại,
 * edge phải khớp cặp gate-edge và có mặt trong danh sách thiết bị EDGE
 * của đúng nhà máy. Chỉ đọc, không mở cổng.
 */
@Service
@Profile("!platform")
public class SystemAdminGateEdgeMasterDataAdapter implements GateEdgeMasterDataPort {

    private final GateManagement gateManagement;
    private final Administration administration;

    public SystemAdminGateEdgeMasterDataAdapter(GateManagement gateManagement,
                                                Administration administration) {
        this.gateManagement = Objects.requireNonNull(gateManagement);
        this.administration = Objects.requireNonNull(administration);
    }

    @Override
    public GateEdgeCheck check(String gateId, String edgeId) {
        GateView gate;
        try {
            gate = gateManagement.findGate(gateId);
        } catch (RuntimeException notFound) {
            return GateEdgeCheck.gateNotFound();
        }
        if (gate == null) {
            return GateEdgeCheck.gateNotFound();
        }
        boolean gateEdgeMatches = gate.edgeId() != null
                && gate.edgeId().equalsIgnoreCase(edgeId);
        boolean edgeExists = administration.getDeviceStatuses(gate.factoryId()).stream()
                .anyMatch(d -> d.deviceId() != null && d.deviceId().equalsIgnoreCase(edgeId)
                        && d.deviceType() != null
                        && d.deviceType().toUpperCase().contains("EDGE")
                        && gate.factoryId().equalsIgnoreCase(d.factoryId()));
        return new GateEdgeCheck(true, gate.factoryId(), gate.status(),
                gateEdgeMatches, edgeExists);
    }
}
