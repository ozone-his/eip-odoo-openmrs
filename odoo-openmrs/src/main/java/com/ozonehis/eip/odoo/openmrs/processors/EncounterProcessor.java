/*
 * Copyright © 2021, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs.processors;

import static org.openmrs.eip.fhir.Constants.HEADER_FHIR_EVENT_TYPE;

import com.ozonehis.eip.odoo.openmrs.handlers.odoo.PartnerHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.odoo.ProductHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.odoo.SaleOrderHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.odoo.SaleOrderLineHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.openmrs.EncounterHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.openmrs.PatientHandler;
import com.ozonehis.eip.odoo.openmrs.model.Partner;
import com.ozonehis.eip.odoo.openmrs.model.SaleOrder;
import com.ozonehis.eip.odoo.openmrs.model.SaleOrderLine;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.camel.CamelExecutionException;
import org.apache.camel.Exchange;
import org.apache.camel.Message;
import org.apache.camel.Processor;
import org.apache.camel.ProducerTemplate;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Patient;
import org.openmrs.eip.EIPException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@Setter
public class EncounterProcessor implements Processor {

    @Value("${odoo.openmrs.enable.visit.sync}")
    private boolean isVisitSyncEnabled;

    @Autowired
    private EncounterHandler encounterHandler;

    @Autowired
    private PatientHandler patientHandler;

    @Autowired
    private PartnerHandler partnerHandler;

    @Autowired
    private ProductHandler productHandler;

    @Autowired
    private SaleOrderHandler saleOrderHandler;

    @Autowired
    private SaleOrderLineHandler saleOrderLineHandler;

    @Override
    public void process(Exchange exchange) throws Exception {
        try (ProducerTemplate producerTemplate = exchange.getContext().createProducerTemplate()) {
            Message message = exchange.getMessage();
            String eventType = message.getHeader(HEADER_FHIR_EVENT_TYPE, String.class);
            if (!isVisitSyncEnabled) {
                return;
            }
            if ("d".equals(eventType)) {
                Object body = message.getBody();
                String resourceUuid =
                        body instanceof Encounter encounter ? encounter.getIdPart() : message.getBody(String.class);
                if (resourceUuid == null || resourceUuid.isBlank()) {
                    log.warn("Encounter delete event has no resource UUID");
                    return;
                }
                SaleOrderLine saleOrderLine = saleOrderLineHandler.getDraftSaleOrderLineByResourceUuid(resourceUuid);
                if (saleOrderLine != null) {
                    saleOrderLineHandler.sendSaleOrderLine(
                            producerTemplate, "direct:odoo-delete-sale-order-line-route", saleOrderLine);
                    saleOrderHandler.cancelSaleOrderWhenNoSaleOrderLine(0, resourceUuid, null, producerTemplate);
                }
                return;
            }
            Encounter encounter = message.getBody(Encounter.class);

            // When isVisitSyncEnabled is enabled, As soon as a Visit is started in OpenMRS a sale order will be created
            // in Odoo
            // and a sale order line with visit type will be added.
            if (encounterHandler.isVisit(encounter)) {
                if ("c".equals(eventType) || "u".equals(eventType)) {
                    if (productHandler.getProduct(encounter) == null) {
                        throw new EIPException("No Odoo product mapped to visit type "
                                + encounterHandler.getVisitType(encounter).getCode());
                    }
                    String patientId =
                            encounter.getSubject().getReferenceElement().getIdPart();
                    if (patientId == null || patientId.isBlank()) {
                        throw new EIPException("Visit has no patient reference: " + encounter.getIdPart());
                    }
                    Patient patient = patientHandler.getPatientByPatientID(patientId);
                    Partner partner = partnerHandler.createOrUpdatePartner(producerTemplate, patient, null);
                    SaleOrder order = saleOrderHandler.getDraftSaleOrderIfExistsByVisitId(encounter.getIdPart(), null);
                    if (order == null) {
                        saleOrderHandler.createSaleOrderWithSaleOrderLine(
                                encounter,
                                encounter,
                                partner,
                                encounter.getIdPart(),
                                patientId,
                                null,
                                producerTemplate);
                    } else {
                        saleOrderHandler.updateSaleOrderIfExistsWithSaleOrderLine(
                                encounter,
                                order,
                                encounter.getIdPart(),
                                partner.getPartnerId(),
                                patientId,
                                null,
                                producerTemplate);
                    }
                }
            }
        } catch (Exception e) {
            throw new CamelExecutionException("Error processing Encounter", exchange, e);
        }
    }
}
