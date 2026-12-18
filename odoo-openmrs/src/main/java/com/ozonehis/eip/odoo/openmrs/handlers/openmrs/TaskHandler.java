/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs.handlers.openmrs;

import ca.uhn.fhir.rest.client.api.IGenericClient;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Task;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Manages FHIR Task resources used to communicate order-level state (such as
 * payment confirmation) between EIP bridges, without either bridge needing
 * direct knowledge of the other system it's ultimately gating access to.
 *
 * A Task's basedOn reference links it to the ServiceRequest it concerns.
 * Task.status carries the outcome of the payment check:
 *  - requested: payment not yet confirmed, still being polled
 *  - accepted: payment confirmed, safe to act on
 *  - rejected: the sale order was cancelled
 */
@Slf4j
@Setter
@Component
public class TaskHandler {

    @Autowired
    private IGenericClient openmrsFhirClient;

    /**
     * Finds the existing Task for a given ServiceRequest, if one exists.
     *
     * <p>The search uses the typed form {@code ?based-on=ServiceRequest/<uuid>}. The OpenMRS FHIR module silently
     * ignores the bare-uuid form {@code ?based-on=<uuid>} and returns every Task in the system.
     *
     * <p>The basedOn link is still re-checked here rather than left to the server: if the search parameter were
     * ignored, the first Task of any order would be returned for every ServiceRequest, and no order after the first
     * would ever get a Task of its own.
     */
    public Task getTaskByServiceRequestId(String serviceRequestId) {
        Bundle bundle = openmrsFhirClient
                .search()
                .forResource(Task.class)
                .where(Task.BASED_ON.hasId("ServiceRequest/" + serviceRequestId))
                .returnBundle(Bundle.class)
                .execute();

        return bundle.getEntry().stream()
                .map(Bundle.BundleEntryComponent::getResource)
                .filter(Task.class::isInstance)
                .map(Task.class::cast)
                .filter(task -> isBasedOn(task, serviceRequestId))
                .findFirst()
                .orElse(null);
    }

    /**
     * Whether a Task's basedOn actually references the given ServiceRequest. References are compared
     * on the trailing id so "ServiceRequest/&lt;uuid&gt;", a bare uuid and an absolute URL all match.
     */
    private boolean isBasedOn(Task task, String serviceRequestId) {
        if (task.getBasedOn() == null) {
            return false;
        }
        return task.getBasedOn().stream()
                .map(org.hl7.fhir.r4.model.Reference::getReference)
                .filter(reference -> reference != null && !reference.isEmpty())
                .anyMatch(reference -> serviceRequestId.equals(reference.substring(reference.lastIndexOf('/') + 1)));
    }

    /**
     * Creates a new Task linked to the given ServiceRequest, with the given
     * status.
     */
    public Task createTask(String serviceRequestId, Task.TaskStatus status) {
        Task task = new Task();
        task.setStatus(status);
        task.setIntent(Task.TaskIntent.ORDER);
        task.setBasedOn(java.util.List.of(new Reference("ServiceRequest/" + serviceRequestId)));

        Task created =
                (Task) openmrsFhirClient.create().resource(task).execute().getResource();

        log.info("Created Task {} for ServiceRequest {} with status {}", created.getIdPart(), serviceRequestId, status);
        return created;
    }

    /**
     * Updates the status of an existing Task.
     */
    public void updateTaskStatus(Task task, Task.TaskStatus status) {
        task.setStatus(status);
        openmrsFhirClient.update().resource(task).execute();
        log.info("Updated Task {} to status {}", task.getIdPart(), status);
    }
}
