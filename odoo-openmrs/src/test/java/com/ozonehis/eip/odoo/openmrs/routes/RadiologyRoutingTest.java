/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs.routes;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

import com.ozonehis.eip.odoo.openmrs.processors.RadiologyPaymentTaskProcessor;
import com.ozonehis.eip.odoo.openmrs.processors.UnpaidImagingAuditProcessor;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.Test;

/** The radiology payment Task poll and the unpaid imaging audit exist only when they are enabled. */
class RadiologyRoutingTest {

    private static DefaultCamelContext contextWith(boolean paymentTaskEnabled, boolean auditEnabled) throws Exception {
        RadiologyPaymentTaskRouting paymentTaskRouting = new RadiologyPaymentTaskRouting();
        paymentTaskRouting.setEnabled(paymentTaskEnabled);
        paymentTaskRouting.setRadiologyPaymentTaskProcessor(mock(RadiologyPaymentTaskProcessor.class));
        UnpaidImagingAuditRouting auditRouting = new UnpaidImagingAuditRouting();
        auditRouting.setEnabled(auditEnabled);
        auditRouting.setUnpaidImagingAuditProcessor(mock(UnpaidImagingAuditProcessor.class));

        DefaultCamelContext context = new DefaultCamelContext();
        context.addRoutes(paymentTaskRouting);
        context.addRoutes(auditRouting);
        return context;
    }

    @Test
    void neitherRouteExistsByDefault() throws Exception {
        try (DefaultCamelContext context = contextWith(false, false)) {
            assertNull(context.getRouteDefinition(RadiologyPaymentTaskRouting.ROUTE_ID));
            assertNull(context.getRouteDefinition(UnpaidImagingAuditRouting.ROUTE_ID));
        }
    }

    @Test
    void thePaymentTaskPollExistsWhenEnabled() throws Exception {
        try (DefaultCamelContext context = contextWith(true, false)) {
            assertNotNull(context.getRouteDefinition(RadiologyPaymentTaskRouting.ROUTE_ID));
            assertNull(context.getRouteDefinition(UnpaidImagingAuditRouting.ROUTE_ID));
        }
    }

    @Test
    void theUnpaidImagingAuditExistsWhenEnabled() throws Exception {
        try (DefaultCamelContext context = contextWith(false, true)) {
            assertNull(context.getRouteDefinition(RadiologyPaymentTaskRouting.ROUTE_ID));
            assertNotNull(context.getRouteDefinition(UnpaidImagingAuditRouting.ROUTE_ID));
        }
    }
}
