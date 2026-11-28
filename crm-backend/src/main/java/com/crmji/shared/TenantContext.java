package com.crmji.shared;

import java.util.UUID;
import java.util.function.Supplier;

/** Tenant of the current thread. Set only from server-side membership, never from a client-supplied value. */
public final class TenantContext {
    private static final ThreadLocal<UUID> CURRENT = new ThreadLocal<>();
    private TenantContext() {}
    public static UUID get() { return CURRENT.get(); }
    public static UUID require() {
        UUID t = CURRENT.get();
        if (t == null) throw new ApiException(401, "NO_TENANT", "No tenant context");
        return t;
    }
    public static void set(UUID t) { if (t == null) CURRENT.remove(); else CURRENT.set(t); }
    public static void clear() { CURRENT.remove(); }
    public static <T> T call(UUID tenant, Supplier<T> s) {
        UUID prev = CURRENT.get();
        set(tenant);
        try { return s.get(); } finally { set(prev); }
    }
    public static void run(UUID tenant, Runnable r) { call(tenant, () -> { r.run(); return null; }); }
}
