package vn.tmc.central.usermgmt.api;

/**
 * Port kiểm master data cổng/edge cho action grant mở cổng.
 * Định nghĩa ở usermgmt.api để usermgmt không phụ thuộc systemadmin.api
 * (tránh cycle Modulith systemadmin &lt;-&gt; usermgmt); adapter thật nằm ở
 * systemadmin.internal và đọc master data cổng/edge của module đó.
 */
public interface GateEdgeMasterDataPort {

    /** Kết quả kiểm một cặp gate/edge trong master data. */
    record GateEdgeCheck(boolean gateFound, String factoryId, String status,
                         boolean gateEdgeMatches, boolean edgeExists) {
        public static GateEdgeCheck gateNotFound() {
            return new GateEdgeCheck(false, null, null, false, false);
        }
    }

    GateEdgeCheck check(String gateId, String edgeId);
}
