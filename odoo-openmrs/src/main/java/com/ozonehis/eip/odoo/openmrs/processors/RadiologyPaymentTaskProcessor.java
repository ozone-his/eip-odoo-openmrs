/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs.processors;

import ca.uhn.fhir.rest.client.api.IGenericClient;
import com.ozonehis.eip.odoo.openmrs.Constants;
import com.ozonehis.eip.odoo.openmrs.RadiologyConcepts;
import com.ozonehis.eip.odoo.openmrs.RadiologyOrderSearch;
import com.ozonehis.eip.odoo.openmrs.client.OdooClient;
import com.ozonehis.eip.odoo.openmrs.handlers.odoo.RadiologyPaymentEvidenceHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.openmrs.EncounterHandler;
import com.ozonehis.eip.odoo.openmrs.handlers.openmrs.TaskHandler;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.hl7.fhir.r4.model.ServiceRequest;
import org.hl7.fhir.r4.model.Task;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Watches active radiology ServiceRequests and tracks their Odoo order
 * status as a FHIR Task linked via basedOn - decoupling downstream
 * consumers (like the Orthanc bridge) from any direct knowledge of Odoo.
 *
 * Task status mapping (constrained by which FHIR Task statuses this
 * OpenMRS version's FHIR2 module can actually persist - confirmed via live
 * testing that only requested/accepted/rejected/completed work; several
 * others, including entered-in-error and failed, fail server-side with a
 * HAPI-0389 error regardless of client-side code):
 *  - requested: Task just created, or a payment check couldn't be
 *    completed (Odoo unreachable, etc.) - treated the same as "not yet
 *    confirmed" rather than as a distinct error state, since this
 *    OpenMRS version cannot persist entered-in-error/failed at all
 *  - accepted: Odoo payment confirmed
 *  - rejected: the Odoo sale order itself was cancelled (state=cancel)
 *
 * This mirrors the payment-check logic previously implemented directly
 * inside the Orthanc bridge's own OdooPaymentGate, moved here since this
 * bridge already owns the OpenMRS<->Odoo relationship, using this
 * project's own established OdooClient (XML-RPC).
 *
 * Fetches the ServiceRequest bundle directly via IGenericClient (matching
 * TaskHandler's approach) rather than this project's openmrs-fhir Camel
 * component, since that component is designed for single-resource-by-ID
 * lookups. Filters by status client-side, since OpenMRS's FHIR2
 * ServiceRequest resource provider does not support the status/_count
 * search parameters (confirmed via a live HTTP 400).
 */
@Slf4j
@Setter
@Component
public class RadiologyPaymentTaskProcessor implements Processor {

    private enum OdooOrderState {
        PENDING,
        CONFIRMED,
        REJECTED
    }

    @Autowired
    private IGenericClient openmrsFhirClient;

    @Autowired
    private OdooClient odooClient;

    @Autowired
    private TaskHandler taskHandler;

    @Autowired
    private EncounterHandler encounterHandler;

    @Autowired
    private RadiologyPaymentEvidenceHandler paymentEvidenceHandler;

    // The radiology concept list lives in RadiologyConcepts, so this processor and the unpaid-imaging audit cannot
    // drift apart. It is configured with RADIOLOGY_CONCEPT_UUIDS.
    @Autowired
    private RadiologyConcepts radiologyConcepts;

    // How far back each poll looks.
    //
    // This must span the whole time an order can wait to be PAID, not just the poll interval. What this processor
    // is waiting for happens in Odoo - an invoice being settled - and that does not touch the ServiceRequest, so
    // the order's _lastUpdated never moves. An order therefore has to stay inside the window from the moment it is
    // placed until someone pays for it.
    private static final int LOOKBACK_DAYS = 7;

    // The visit each watched order belongs to. An order never moves to another visit, so it is resolved once
    // rather than on every poll. Only orders still being watched are kept.
    private final Map<String, String> visitUuidByServiceRequest = new ConcurrentHashMap<>();

    // Orders that ended the previous poll still waiting for payment, with when they were first seen
    // waiting. Kept so that the poll reports a change in what it waits for, and warns when an order
    // drops out of the look-back window unpaid, instead of re-checking the same orders in silence.
    private Map<String, Instant> awaitingPayment = new LinkedHashMap<>();

    @Override
    public void process(Exchange exchange) {
        // Bounded by _lastUpdated AND by the radiology concepts: an unfiltered search returns every ServiceRequest
        // on every poll and does not finish within the read timeout on a real dataset. Filtering on status is
        // not possible: the OpenMRS FHIR module rejects `status` as a search parameter with HTTP 400, which is why
        // the status check below stays client-side - as does the concept check, in case the `code` filter is ever
        // dropped silently.
        String since =
                ZonedDateTime.now(ZoneOffset.UTC).minusDays(LOOKBACK_DAYS).format(DateTimeFormatter.ISO_INSTANT);

        List<ServiceRequest> serviceRequests;
        try {
            serviceRequests = RadiologyOrderSearch.find(openmrsFhirClient, radiologyConcepts, since);
        } catch (Exception e) {
            // Nothing is changed and the awaiting-payment bookkeeping is left alone: treating a failed
            // search as "no orders" would report every watched order as having left the window.
            log.warn(
                    "Radiology payment poll skipped: the ServiceRequest search failed ({}). Retrying on the"
                            + " next poll.",
                    RadiologyOrderSearch.describe(e));
            exchange.setProperty(Exchange.ROUTE_STOP, Boolean.TRUE);
            return;
        }
        log.debug("ServiceRequest search returned {} entries", serviceRequests.size());

        Set<String> inWindow = new HashSet<>();
        Map<String, Instant> stillAwaiting = new LinkedHashMap<>();
        for (ServiceRequest serviceRequest : serviceRequests) {
            String serviceRequestId = serviceRequest.getIdElement().getIdPart();
            inWindow.add(serviceRequestId);
            log.debug("ServiceRequest {} status={}", serviceRequestId, serviceRequest.getStatus());

            if (serviceRequest.getStatus() != ServiceRequest.ServiceRequestStatus.ACTIVE) {
                continue;
            }

            if (!isRadiologyOrder(serviceRequest)) {
                continue;
            }

            Task existingTask = taskHandler.getTaskByServiceRequestId(serviceRequestId);
            log.debug(
                    "ServiceRequest {} existing Task status={}",
                    serviceRequestId,
                    existingTask == null ? "none" : existingTask.getStatus());
            if (existingTask != null
                    && (existingTask.getStatus() == Task.TaskStatus.ACCEPTED
                            || existingTask.getStatus() == Task.TaskStatus.REJECTED)) {
                // Already reached a final state - nothing further to do.
                continue;
            }

            if (existingTask == null) {
                existingTask = taskHandler.createTask(serviceRequestId, Task.TaskStatus.REQUESTED);
            }

            String patientUuid =
                    serviceRequest.getSubject().getReferenceElement().getIdPart();
            String procedureDesc = serviceRequest.getCode().getText() != null
                    ? serviceRequest.getCode().getText()
                    : "";

            // When this order was placed. Used to reject sale order lines that predate it - see
            // checkOdooOrderState. Falls back to the resource's lastUpdated if authoredOn is
            // absent, and to null (meaning "cannot bound it") rather than to "now", because
            // defaulting to now would reject every legitimate line.
            Date authoredOn = serviceRequest.getAuthoredOn();
            if (authoredOn == null && serviceRequest.getMeta() != null) {
                authoredOn = serviceRequest.getMeta().getLastUpdated();
            }

            // The visit this order belongs to, which is what a payment has to share with it.
            // Null when it cannot be resolved - checkOdooOrderState then falls back to the older,
            // looser patient-wide match rather than refusing to gate at all.
            String visitUuid = resolveVisitUuid(serviceRequest);

            OdooOrderState state =
                    processOrderStateCheck(patientUuid, visitUuid, procedureDesc, authoredOn, existingTask);
            if (state == OdooOrderState.PENDING) {
                stillAwaiting.put(serviceRequestId, awaitingPayment.getOrDefault(serviceRequestId, Instant.now()));
            }
        }

        reportAwaitingPayment(stillAwaiting, inWindow);
    }

    /** The orders the last poll left waiting for payment. */
    Set<String> getAwaitingPayment() {
        return awaitingPayment.keySet();
    }

    /**
     * Says what the poll is waiting for, and only when that changes.
     *
     * <p>An unpaid radiology order is re-checked on every poll until its line is paid, its sale order is
     * cancelled, the order stops being active, or it leaves the {@value #LOOKBACK_DAYS}-day window. That
     * is by design. An order that leaves the window unpaid is never re-examined, so a payment made after that
     * will not accept its Task; that case is a WARN.
     */
    void reportAwaitingPayment(Map<String, Instant> stillAwaiting, Set<String> inWindow) {
        for (Map.Entry<String, Instant> previous : awaitingPayment.entrySet()) {
            String serviceRequestId = previous.getKey();
            if (stillAwaiting.containsKey(serviceRequestId)) {
                continue;
            }
            if (!inWindow.contains(serviceRequestId)) {
                log.warn(
                        "Radiology order {} is no longer watched: it was not paid within the {}-day window (waiting"
                                + " since {}). Its Task stays requested, so a later payment will not release the exam"
                                + " to the worklist.",
                        serviceRequestId,
                        LOOKBACK_DAYS,
                        previous.getValue());
            } else {
                log.info("Radiology order {} is no longer awaiting payment", serviceRequestId);
            }
        }
        for (String serviceRequestId : stillAwaiting.keySet()) {
            if (!awaitingPayment.containsKey(serviceRequestId)) {
                log.info(
                        "Radiology order {} awaits payment in Odoo. It is re-checked on every poll until it is paid,"
                                + " its sale order is cancelled, or it is {} days old.",
                        serviceRequestId,
                        LOOKBACK_DAYS);
            }
        }
        if (!stillAwaiting.keySet().equals(awaitingPayment.keySet())) {
            log.info("{} radiology order(s) awaiting payment: {}", stillAwaiting.size(), stillAwaiting.keySet());
        }
        awaitingPayment = stillAwaiting;
        visitUuidByServiceRequest.keySet().retainAll(stillAwaiting.keySet());
    }

    /**
     * Odoo returns datetimes as "yyyy-MM-dd HH:mm:ss" in UTC, with no zone marker and sometimes
     * with fractional seconds. Returns null rather than throwing when the value is missing or in
     * an unexpected shape, so the caller can decide what an unknown date means - here, to skip
     * the line rather than accept it.
     */
    private Instant parseOdooDate(Object value) {
        if (value == null) {
            return null;
        }
        String raw = String.valueOf(value).trim();
        if (raw.isEmpty() || "false".equals(raw)) {
            return null;
        }
        int dot = raw.indexOf('.');
        if (dot > 0) {
            raw = raw.substring(0, dot);
        }
        try {
            return LocalDateTime.parse(raw.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            log.warn("Unparseable Odoo create_date '{}'", value);
            return null;
        }
    }

    private boolean isRadiologyOrder(ServiceRequest serviceRequest) {
        return radiologyConcepts.isRadiologyOrder(serviceRequest);
    }

    /**
     * The uuid of the visit an order belongs to, or null if it cannot be resolved.
     *
     * <p>Odoo groups a visit's charges into one sale order keyed on this uuid
     * (client_order_ref), so it is the link between an order and the money paid for it.
     */
    private String resolveVisitUuid(ServiceRequest serviceRequest) {
        String serviceRequestId = serviceRequest.getIdElement().getIdPart();
        String cached = visitUuidByServiceRequest.get(serviceRequestId);
        if (cached != null) {
            return cached;
        }
        try {
            if (serviceRequest.getEncounter() == null
                    || serviceRequest.getEncounter().getReference() == null) {
                return null;
            }
            String encounterId = serviceRequest.getEncounter().getReference().split("/")[1];
            org.hl7.fhir.r4.model.Encounter encounter = encounterHandler.getEncounterByEncounterID(encounterId);
            if (encounter == null
                    || encounter.getPartOf() == null
                    || encounter.getPartOf().getReference() == null) {
                return null;
            }
            String visitUuid = encounter.getPartOf().getReference().split("/")[1];
            visitUuidByServiceRequest.put(serviceRequestId, visitUuid);
            return visitUuid;
        } catch (Exception e) {
            log.warn(
                    "Could not resolve the visit for ServiceRequest {}: {}",
                    serviceRequest.getIdElement().getIdPart(),
                    e.getMessage());
            return null;
        }
    }

    /** Returns the state found, or PENDING when the check could not be completed. */
    private OdooOrderState processOrderStateCheck(
            String patientUuid, String visitUuid, String procedureDesc, Date authoredOn, Task existingTask) {
        try {
            OdooOrderState state = checkOdooOrderState(patientUuid, visitUuid, procedureDesc, authoredOn);
            switch (state) {
                case CONFIRMED:
                    taskHandler.updateTaskStatus(existingTask, Task.TaskStatus.ACCEPTED);
                    break;
                case REJECTED:
                    taskHandler.updateTaskStatus(existingTask, Task.TaskStatus.REJECTED);
                    break;
                case PENDING:
                default:
                    // Stays at requested - re-check on next poll.
                    break;
            }
            return state;
        } catch (Exception e) {
            // A genuine check failure - treated the same as "not yet
            // confirmed" (stays at requested), since this OpenMRS version
            // cannot persist a distinct error status for Task.
            log.warn(
                    "Payment check failed for patient {} procedure '{}': {} (cause: {})",
                    patientUuid,
                    procedureDesc,
                    e.getMessage(),
                    e.getCause() != null ? e.getCause().getMessage() : "none",
                    e);
            return OdooOrderState.PENDING;
        }
    }

    /**
     * Checks the Odoo sale order's own state (for rejection/cancellation)
     * and, if not rejected, its payment status. Logic ported from the
     * Orthanc bridge's original OdooPaymentGate, adapted to this project's
     * established OdooClient (XML-RPC), and extended to also check the
     * order's own cancellation state.
     */
    private OdooOrderState checkOdooOrderState(
            String patientUuid, String visitUuid, String procedureDesc, Date authoredOn) throws Exception {
        // Scoped to the order's OWN visit, not just its patient.
        //
        // Odoo groups a visit's charges into one sale order keyed on the visit uuid, so a payment for this order
        // can only be a line on that sale order. Searching by patient alone lets a payment made in one visit answer
        // for an order placed in another. Time bounding alone cannot fix that: it rejects a line OLDER than the
        // order, but says nothing about a NEWER payment reaching backwards. Sharing a visit is the constraint that
        // does.
        //
        // What this still cannot separate is two identical procedures within ONE visit: lines are
        // deduplicated per product, so both orders share a single line and paying once admits both.
        // Closing that needs a per-ServiceRequest link on the line, which Odoo does not carry today.
        List<Object> lineCriteria = visitUuid != null
                ? Arrays.asList(
                        Arrays.asList("order_id.partner_id.ref", "=", patientUuid),
                        Arrays.asList("order_id.client_order_ref", "=", visitUuid))
                : Arrays.asList(Arrays.asList("order_id.partner_id.ref", "=", patientUuid));
        if (visitUuid == null) {
            log.warn("No visit resolved for this order - falling back to a patient-wide payment match, "
                    + "which can admit a scan paid for in a different visit");
        }
        Object[] lines = odooClient.searchAndRead(
                Constants.SALE_ORDER_LINE_MODEL, lineCriteria, RadiologyPaymentEvidenceHandler.LINE_FIELDS);

        log.debug("Sale order lines found: {}", lines == null ? "null" : lines.length);
        if (lines == null || lines.length == 0) {
            log.debug("No sale order lines for patient {} - not yet confirmed", patientUuid);
            return OdooOrderState.PENDING;
        }

        String matchKey = procedureDesc != null && procedureDesc.length() > 6
                ? procedureDesc.substring(0, 6).toLowerCase()
                : (procedureDesc != null ? procedureDesc.toLowerCase() : "");

        // Only lines that could belong to THIS order, and genuinely the most recent of those.
        //
        // Taking the first line whose name matches the procedure, with no regard to when it was created, lets any
        // older line for the same procedure answer for a new order: one paid exam would then authorise every later
        // exam of the same type for that patient.
        //
        // Odoo has no per-ServiceRequest link to key on: sale orders are grouped per visit
        // (client_order_ref = visit uuid) and lines deduplicated per product, so two orders for
        // the same procedure in one visit share a single line. Until a line carries the
        // ServiceRequest id, the tightest available bound is time: a line raised BEFORE the order
        // was authored cannot be payment for it.
        //
        // The 60s tolerance absorbs clock skew between OpenMRS and Odoo. It is deliberately small:
        // the line is written by this bridge seconds after the order, so a legitimate line is
        // never more than moments older than authoredOn.
        java.util.Map<?, ?> mostRecentLine = null;
        Instant cutoff = authoredOn == null ? null : authoredOn.toInstant().minusSeconds(60);
        Instant bestCreated = null;

        for (Object lineObj : lines) {
            java.util.Map<?, ?> line = (java.util.Map<?, ?>) lineObj;
            String lineName = String.valueOf(line.get("name")).toLowerCase();
            if (matchKey.isEmpty() || !lineName.contains(matchKey)) {
                continue;
            }

            Instant created = parseOdooDate(line.get("create_date"));
            if (cutoff != null) {
                if (created == null) {
                    log.warn(
                            "Sale order line {} has no parseable create_date - ignoring it rather than "
                                    + "risk accepting an unrelated older line",
                            line.get("id"));
                    continue;
                }
                if (created.isBefore(cutoff)) {
                    log.info(
                            "Ignoring sale order line {} created {} - predates order authored {}",
                            line.get("id"),
                            created,
                            authoredOn.toInstant());
                    continue;
                }
            }

            if (bestCreated == null || (created != null && created.isAfter(bestCreated))) {
                mostRecentLine = line;
                bestCreated = created;
            }
        }

        log.debug("matchKey={} mostRecentLine={}", matchKey, mostRecentLine);
        if (mostRecentLine == null) {
            log.debug(
                    "No sale order line for procedure '{}' raised on or after this order was authored "
                            + "(patient {}) - not yet confirmed",
                    procedureDesc,
                    patientUuid);
            return OdooOrderState.PENDING;
        }

        Object orderIdField = mostRecentLine.get("order_id");
        Integer orderId = null;
        String orderName = "";
        if (orderIdField instanceof Object[] && ((Object[]) orderIdField).length > 1) {
            Object idObj = ((Object[]) orderIdField)[0];
            orderId = idObj instanceof Number ? ((Number) idObj).intValue() : null;
            orderName = String.valueOf(((Object[]) orderIdField)[1]);
        }
        if (orderId == null) {
            throw new IllegalStateException("Could not resolve order id for sale order line");
        }

        // Check the sale order's own state first - a cancelled order is
        // rejected regardless of any prior payment activity.
        List<Object> orderCriteria = Arrays.asList(Arrays.asList("id", "=", orderId));
        Object[] orders = odooClient.searchAndRead("sale.order", orderCriteria, Arrays.asList("id", "state"));
        if (orders != null && orders.length > 0) {
            java.util.Map<?, ?> order = (java.util.Map<?, ?>) orders[0];
            String orderState = String.valueOf(order.get("state"));
            if ("cancel".equals(orderState)) {
                log.info("Sale order {} is cancelled - rejecting", orderName);
                return OdooOrderState.REJECTED;
            }
        }

        // Paid means the invoice carrying THIS line is paid - not any paid invoice on the sale order, which would
        // let a paid down payment accept an order whose own invoice is unpaid. The rule is shared with the
        // unpaid-imaging audit so the two cannot disagree; see RadiologyPaymentEvidenceHandler.
        if (paymentEvidenceHandler.isLinePaid(mostRecentLine)) {
            return OdooOrderState.CONFIRMED;
        }
        log.debug(
                "Sale order line {} on {} has no paid invoice of its own - not yet confirmed",
                mostRecentLine.get("id"),
                orderName);
        return OdooOrderState.PENDING;
    }
}
