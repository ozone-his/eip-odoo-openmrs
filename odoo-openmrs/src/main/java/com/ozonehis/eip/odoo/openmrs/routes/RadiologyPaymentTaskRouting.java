/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs.routes;

import com.ozonehis.eip.odoo.openmrs.processors.RadiologyPaymentTaskProcessor;
import lombok.Setter;
import org.apache.camel.LoggingLevel;
import org.apache.camel.builder.RouteBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Setter
@Component
public class RadiologyPaymentTaskRouting extends RouteBuilder {

    static final String ROUTE_ID = "radiology-payment-task-poll";

    private static final String SCHEDULE = "scheduler:radiology-payment-task-poll?initialDelay=60000&delay=30000";

    @Value("${odoo.openmrs.enable.radiology.payment.task:false}")
    private boolean enabled;

    @Autowired
    private RadiologyPaymentTaskProcessor radiologyPaymentTaskProcessor;

    @Override
    public void configure() {
        if (!enabled) {
            log.info("Radiology payment Task poll is disabled (odoo.openmrs.enable.radiology.payment.task=false)");
            return;
        }
        from(SCHEDULE)
                .routeId(ROUTE_ID)
                .log(LoggingLevel.INFO, "Polling for active radiology ServiceRequests to check Odoo payment status...")
                .process(radiologyPaymentTaskProcessor)
                .log(LoggingLevel.INFO, "Radiology payment Task check complete.")
                .end();
    }
}
