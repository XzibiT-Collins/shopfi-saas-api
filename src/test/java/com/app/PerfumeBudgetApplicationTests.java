package com.app;

import com.app.support.AbstractPostgresIntegrationTest;
import org.junit.jupiter.api.Test;

/** Full-context smoke test on PostgreSQL (master + tenant_template migrated, ddl-auto=validate). */
class PerfumeBudgetApplicationTests extends AbstractPostgresIntegrationTest {

	@Test
	void contextLoads() {
	}

}
