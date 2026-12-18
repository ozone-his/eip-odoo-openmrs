/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ca.uhn.fhir.rest.client.api.IGenericClient;
import com.ozonehis.eip.odoo.openmrs.FakeOdoo;
import com.ozonehis.eip.odoo.openmrs.FakeServiceRequestSearch;
import com.ozonehis.eip.odoo.openmrs.RadiologyConcepts;
import com.ozonehis.eip.odoo.openmrs.client.OdooClient;
import com.ozonehis.eip.odoo.openmrs.handlers.odoo.RadiologyPaymentEvidenceHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.openmrs.EncounterHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.openmrs.TaskHandler;
import java.util.Date;
import java.util.Set;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.ServiceRequest;
import org.hl7.fhir.r4.model.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The payment processor's acceptance decision: a Task is accepted only when the
 * invoice carrying the order's own sale order line is paid.
 */
class RadiologyPaymentTaskProcessorTest {

    private static final String SR_ID = "22222222-aaaa-4bbb-8ccc-000000000003";

    private static final String ENCOUNTER = "encounter-uuid";

    private static final String PROCEDURE = "Pelvis X-ray";

    private static final Date ORDERED = Date.from(java.time.Instant.parse("2026-09-10T08:00:00Z"));

    private static final String XRAY = "11111111-aaaa-4bbb-8ccc-000000000001";

    private static final String ULTRASOUND = "11111111-aaaa-4bbb-8ccc-000000000002";

    private FakeOdoo odoo;

    private FakeServiceRequestSearch server;

    private TaskHandler taskHandler;

    private Task task;

    private EncounterHandler encounterHandler;

    private RadiologyPaymentTaskProcessor processor;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setup() {
        server = new FakeServiceRequestSearch();
        IGenericClient fhirClient = server.client;
        server.firstPage = asked -> FakeServiceRequestSearch.bundleOf(false, serviceRequest(XRAY, PROCEDURE));

        task = new Task();
        task.setId("22222222-aaaa-4bbb-8ccc-000000000001");
        task.setStatus(Task.TaskStatus.REQUESTED);
        taskHandler = mock(TaskHandler.class);
        when(taskHandler.getTaskByServiceRequestId(SR_ID)).thenReturn(task);

        encounterHandler = mock(EncounterHandler.class);
        Encounter encounter = new Encounter();
        encounter.setPartOf(new Reference("Encounter/" + FakeOdoo.VISIT));
        when(encounterHandler.getEncounterByEncounterID(ENCOUNTER)).thenReturn(encounter);

        OdooClient odooClient = mock(OdooClient.class);
        odoo = new FakeOdoo(odooClient);
        odoo.saleOrder(1, "S00007");
        RadiologyPaymentEvidenceHandler evidence = new RadiologyPaymentEvidenceHandler();
        evidence.setOdooClient(odooClient);

        processor = new RadiologyPaymentTaskProcessor();
        processor.setOpenmrsFhirClient(fhirClient);
        processor.setOdooClient(odooClient);
        processor.setTaskHandler(taskHandler);
        processor.setEncounterHandler(encounterHandler);
        processor.setPaymentEvidenceHandler(evidence);
        processor.setRadiologyConcepts(new RadiologyConcepts(XRAY + "," + ULTRASOUND));
    }

    private static ServiceRequest serviceRequest(String concept, String procedure) {
        ServiceRequest sr = new ServiceRequest();
        sr.setId(SR_ID);
        sr.setStatus(ServiceRequest.ServiceRequestStatus.ACTIVE);
        sr.getCode().setText(procedure).addCoding().setCode(concept);
        sr.setSubject(new Reference("Patient/" + FakeOdoo.PATIENT));
        sr.setEncounter(new Reference("Encounter/" + ENCOUNTER));
        sr.getMeta().setLastUpdated(ORDERED);
        return sr;
    }

    private void poll() {
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        processor.process(exchange);
    }

    /** A paid down payment invoice must not accept an order whose own invoice is unpaid. */
    @Test
    void paidDownPaymentWithUnpaidFinalInvoiceIsNotAccepted() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.line(6201, 1, "Down payment", 1, "2026-09-10 08:10:00");
        odoo.paidInvoice(8, "INV/2026/09/0008", 6201);
        odoo.unpaidInvoice(9, "INV/2026/09/0009", 1.0, 6200, 6201);

        poll();

        verify(taskHandler, never()).updateTaskStatus(any(), eq(Task.TaskStatus.ACCEPTED));
    }

    @Test
    void paidFinalInvoiceIsAccepted() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.line(6201, 1, "Down payment", 1, "2026-09-10 08:10:00");
        odoo.paidInvoice(8, "INV/2026/09/0008", 6201);
        odoo.paidInvoice(9, "INV/2026/09/0009", 6200, 6201);

        poll();

        verify(taskHandler).updateTaskStatus(task, Task.TaskStatus.ACCEPTED);
    }

    @Test
    void radiologyLineOnlyOnTheUnpaidOfTwoInvoicesIsNotAccepted() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.line(6202, 1, "CONS1 - Consultation", 1, "2026-09-10 08:00:01");
        odoo.paidInvoice(7, "INV/2026/09/0007", 6202);
        odoo.unpaidInvoice(9, "INV/2026/09/0009", 1.0, 6200);

        poll();

        verify(taskHandler, never()).updateTaskStatus(any(), eq(Task.TaskStatus.ACCEPTED));
    }

    @Test
    void creditNoteReversingThePaidInvoiceIsNotAccepted() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.paidInvoice(9, "INV/2026/09/0009", 6200);
        odoo.move(10, "RINV/2026/09/0001", "out_refund", "posted", "paid", 0.0, 9);

        poll();

        verify(taskHandler, never()).updateTaskStatus(any(), eq(Task.TaskStatus.ACCEPTED));
    }

    @Test
    void anotherPatientsPaidInvoiceIsNotAccepted() {
        odoo.saleOrder(3, "S00020", "other-patient", "other-visit", "sale");
        odoo.line(6300, 3, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.paidInvoice(20, "INV/2026/09/0020", 6300);

        poll();

        verify(taskHandler, never()).updateTaskStatus(any(), eq(Task.TaskStatus.ACCEPTED));
    }

    /** Any configured concept is a radiology order, not only the first. */
    @Test
    void paidUltrasoundOrderIsAccepted() {
        String ultrasound = "Abdominal ultrasound";
        server.firstPage = asked -> FakeServiceRequestSearch.bundleOf(false, serviceRequest(ULTRASOUND, ultrasound));
        odoo.line(6200, 1, ultrasound, 1, "2026-09-10 08:00:05");
        odoo.paidInvoice(9, "INV/2026/09/0009", 6200);

        poll();

        verify(taskHandler).updateTaskStatus(task, Task.TaskStatus.ACCEPTED);
    }

    /**
     * An unpaid order is re-checked on every poll, and each check used to read its Encounter
     * again. The visit is now resolved once per watched order.
     */
    @Test
    void unpaidOrderResolvesItsVisitOnceAcrossPolls() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.unpaidInvoice(9, "INV/2026/09/0009", 1.0, 6200);

        poll();
        poll();
        poll();

        verify(encounterHandler, times(1)).getEncounterByEncounterID(ENCOUNTER);
        verify(taskHandler, never()).updateTaskStatus(any(), eq(Task.TaskStatus.ACCEPTED));
        assertEquals(Set.of(SR_ID), processor.getAwaitingPayment());
    }

    /** Once paid, the order is no longer waited for. */
    @Test
    void paidOrderIsNoLongerAwaitingPayment() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.unpaidInvoice(9, "INV/2026/09/0009", 1.0, 6200);
        poll();
        assertEquals(Set.of(SR_ID), processor.getAwaitingPayment());

        task.setStatus(Task.TaskStatus.ACCEPTED);
        poll();

        assertTrue(processor.getAwaitingPayment().isEmpty());
    }

    /**
     * An order that leaves the look-back window unpaid stops being watched (it is reported at
     * WARN), and its visit is no longer kept.
     */
    @Test
    void orderLeavingTheWindowUnpaidIsDropped() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.unpaidInvoice(9, "INV/2026/09/0009", 1.0, 6200);
        poll();

        server.firstPage = asked -> new Bundle();
        poll();
        assertTrue(processor.getAwaitingPayment().isEmpty());

        server.firstPage = asked -> FakeServiceRequestSearch.bundleOf(false, serviceRequest(XRAY, PROCEDURE));
        poll();

        verify(encounterHandler, times(2)).getEncounterByEncounterID(ENCOUNTER);
    }

    /** The search carries the radiology concepts and the seven-day window, nothing else. */
    @Test
    void searchAsksForTheRadiologyConceptsWithinTheWindow() {
        poll();

        assertTrue(server.searches.size() >= 1);
        java.util.Set<String> sent = new java.util.HashSet<>();
        for (java.util.Map<String, String> asked : server.searches) {
            sent.addAll(java.util.Arrays.asList(asked.get("code").split(",")));
            assertTrue(asked.get("_lastUpdated").startsWith("gt"));
        }
        assertEquals(Set.of(XRAY, ULTRASOUND), sent);
        java.time.Instant since = java.time.Instant.parse(
                server.searches.get(0).get("_lastUpdated").substring(2));
        assertTrue(java.time.Duration.between(since, java.time.Instant.now())
                        .minus(java.time.Duration.ofDays(7))
                        .abs()
                        .toMinutes()
                < 2);
    }

    /** The server's filter is trusted to narrow, not to decide: an order outside the list is ignored. */
    @Test
    void orderOutsideTheRadiologyListIsIgnored() {
        server.firstPage = asked -> FakeServiceRequestSearch.bundleOf(
                false, serviceRequest("22222222-aaaa-4bbb-8ccc-000000000002", "BI07 - Hemoglobine"));

        poll();

        verify(taskHandler, never()).getTaskByServiceRequestId(any());
        assertTrue(processor.getAwaitingPayment().isEmpty());
    }

    /** A week of orders arrives in pages, and an order on a later page is still released. */
    @Test
    void orderOnALaterPageIsReleased() {
        Bundle first = FakeServiceRequestSearch.bundleOf(true);
        Bundle second = FakeServiceRequestSearch.bundleOf(false, serviceRequest(XRAY, PROCEDURE));
        server.nextPages.put(first, second);
        server.firstPage = asked -> first;
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.paidInvoice(9, "INV/2026/09/0009", 6200);

        poll();

        verify(taskHandler).updateTaskStatus(task, Task.TaskStatus.ACCEPTED);
    }

    /** The requirement behind the seven-day window: an order placed days ago and paid today is released. */
    @Test
    void orderPlacedDaysAgoAndPaidTodayIsReleased() {
        Date fiveDaysAgo = Date.from(java.time.Instant.now().minus(java.time.Duration.ofDays(5)));
        ServiceRequest old = serviceRequest(XRAY, PROCEDURE);
        old.getMeta().setLastUpdated(fiveDaysAgo);
        old.setAuthoredOn(fiveDaysAgo);
        server.firstPage = asked -> FakeServiceRequestSearch.bundleOf(false, old);
        String authored = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC)
                .format(fiveDaysAgo.toInstant().plusSeconds(5));
        odoo.line(6200, 1, PROCEDURE, 1, authored);
        odoo.paidInvoice(9, "INV/2026/09/0009", 6200);

        poll();

        verify(taskHandler).updateTaskStatus(task, Task.TaskStatus.ACCEPTED);
    }

    /**
     * A search that fails (here a read timeout) skips the cycle without throwing and without
     * dropping what is being watched - an empty answer would have reported every watched order as having
     * left the window.
     */
    @Test
    void failedSearchSkipsTheCycleAndKeepsWhatIsWatched() {
        odoo.line(6200, 1, PROCEDURE, 1, "2026-09-10 08:00:05");
        odoo.unpaidInvoice(9, "INV/2026/09/0009", 1.0, 6200);
        poll();
        assertEquals(Set.of(SR_ID), processor.getAwaitingPayment());

        server.firstPage = asked -> {
            throw new ca.uhn.fhir.rest.client.exceptions.FhirClientConnectionException(
                    "HAPI-1361", new java.net.SocketTimeoutException("Read timed out"));
        };
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        processor.process(exchange);

        assertEquals(Set.of(SR_ID), processor.getAwaitingPayment());
        assertEquals(Boolean.TRUE, exchange.getProperty(Exchange.ROUTE_STOP));
    }
}
