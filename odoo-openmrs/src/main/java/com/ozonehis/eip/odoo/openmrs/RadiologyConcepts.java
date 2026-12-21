/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.model.ServiceRequest;

/**
 * What counts as a radiology order: a ServiceRequest whose code carries one of the concept uuids listed in the
 * {@value #PROPERTY} property (environment variable {@code RADIOLOGY_CONCEPT_UUIDS}, comma separated).
 *
 * <p>There is no built-in list. With no value nothing is a radiology order, so the radiology payment Task poll and
 * the unpaid imaging audit find nothing to do.
 *
 * <p>A value that contains anything that is not a uuid is rejected as a whole, with a WARN, and the list is empty:
 * a partial list would quietly leave out the mistyped concept.
 */
@Slf4j
public class RadiologyConcepts {

    /** Property the list is read from. Spring maps the environment variable RADIOLOGY_CONCEPT_UUIDS onto it. */
    public static final String PROPERTY = "radiology.concept.uuids";

    private static final Pattern UUID =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final Set<String> uuids;

    /**
     * @param configured the raw {@value #PROPERTY} value; null or blank means no radiology concepts
     */
    public RadiologyConcepts(String configured) {
        this.uuids = resolve(configured);
    }

    public Set<String> getUuids() {
        return uuids;
    }

    public boolean isRadiologyOrder(ServiceRequest serviceRequest) {
        if (serviceRequest == null || serviceRequest.getCode() == null) {
            return false;
        }
        return serviceRequest.getCode().getCoding().stream().anyMatch(coding -> uuids.contains(coding.getCode()));
    }

    private static Set<String> resolve(String configured) {
        if (configured == null || configured.trim().isEmpty()) {
            log.info("{} is not set: no order is treated as a radiology order", PROPERTY);
            return Collections.emptySet();
        }
        Set<String> parsed = new LinkedHashSet<>();
        List<String> invalid = new ArrayList<>();
        for (String entry : configured.split(",")) {
            String uuid = entry.trim();
            if (uuid.isEmpty()) {
                continue;
            }
            if (UUID.matcher(uuid).matches()) {
                parsed.add(uuid);
            } else {
                invalid.add(uuid);
            }
        }
        if (!invalid.isEmpty()) {
            log.warn(
                    "{} is invalid (not uuids: {}) and is ignored as a whole: no order is treated as a radiology"
                            + " order. Value was '{}'",
                    PROPERTY,
                    invalid,
                    configured);
            return Collections.emptySet();
        }
        log.info("{} set: {} radiology concepts: {}", PROPERTY, parsed.size(), parsed);
        return Collections.unmodifiableSet(parsed);
    }
}
