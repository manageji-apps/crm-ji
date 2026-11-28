package com.crmji.shared;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Stamps every checked-out connection with the current tenant ("app.tenant_id") so PostgreSQL Row-Level Security
 * applies even if a repository query forgets its tenant predicate. The value is overwritten on every checkout,
 * so a pooled connection never carries the previous request's tenant.
 */
public class TenantAwareDataSource extends DelegatingDataSource {
    public TenantAwareDataSource(DataSource target) { super(target); }

    @Override public Connection getConnection() throws SQLException { return stamp(super.getConnection()); }
    @Override public Connection getConnection(String u, String p) throws SQLException { return stamp(super.getConnection(u, p)); }

    private Connection stamp(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, false)")) {
            java.util.UUID t = TenantContext.get();
            ps.setString(1, t == null ? "" : t.toString());
            ps.execute();
        } catch (SQLException e) { c.close(); throw e; }
        return c;
    }
}
