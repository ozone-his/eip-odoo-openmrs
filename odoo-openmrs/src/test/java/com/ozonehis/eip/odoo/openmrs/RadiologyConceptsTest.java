/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.odoo.openmrs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import org.hl7.fhir.r4.model.ServiceRequest;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** The radiology concept list comes from configuration only, and a mistyped list is never used in part. */
class RadiologyConceptsTest {

    private static final String XRAY = "11111111-aaaa-4bbb-8ccc-000000000001";

    private static final String ULTRASOUND = "11111111-aaaa-4bbb-8ccc-000000000002";

    private static final String OTHER = "11111111-2222-3333-4444-555555555555";

    private static ServiceRequest order(String conceptUuid) {
        ServiceRequest sr = new ServiceRequest();
        sr.getCode().addCoding().setCode(conceptUuid);
        return sr;
    }

    @Test
    void nothingIsARadiologyOrderWhenNoListIsConfigured() {
        for (String blank : new String[] {null, "", "   ", ",", " , ,"}) {
            RadiologyConcepts concepts = new RadiologyConcepts(blank);
            assertTrue(concepts.getUuids().isEmpty(), "for '" + blank + "'");
            assertFalse(concepts.isRadiologyOrder(order(XRAY)));
        }
    }

    @Test
    void theConfiguredConceptsAreRadiologyOrders() {
        RadiologyConcepts concepts = new RadiologyConcepts(" " + XRAY + " , " + ULTRASOUND + ",");

        assertEquals(new LinkedHashSet<>(Arrays.asList(XRAY, ULTRASOUND)), concepts.getUuids());
        assertTrue(concepts.isRadiologyOrder(order(XRAY)));
        assertTrue(concepts.isRadiologyOrder(order(ULTRASOUND)));
        assertFalse(concepts.isRadiologyOrder(order(OTHER)));
    }

    @Test
    void aListWithAnythingThatIsNotAUuidIsIgnoredAsAWhole() {
        // One typo must not leave a partial list: that would drop the mistyped concept in silence.
        RadiologyConcepts concepts = new RadiologyConcepts(XRAY + ",not-a-uuid," + ULTRASOUND);

        assertTrue(concepts.getUuids().isEmpty());
        assertFalse(concepts.isRadiologyOrder(order(XRAY)));
    }

    @Test
    void ordersWithoutACodeAreNotMatched() {
        RadiologyConcepts concepts = new RadiologyConcepts(XRAY);

        assertFalse(concepts.isRadiologyOrder(null));
        assertFalse(concepts.isRadiologyOrder(new ServiceRequest()));
        assertFalse(concepts.isRadiologyOrder(order(OTHER)));
        assertTrue(concepts.isRadiologyOrder(order(XRAY)));
    }

    @Test
    void theEnvironmentVariableRadiologyConceptUuidsResolvesTheProperty() {
        StandardEnvironment environment = new StandardEnvironment();
        environment
                .getPropertySources()
                .replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Collections.<String, Object>singletonMap("RADIOLOGY_CONCEPT_UUIDS", XRAY)));

        String resolved = environment.resolvePlaceholders("${" + RadiologyConcepts.PROPERTY + ":}");

        assertEquals(XRAY, resolved);
        assertEquals(Collections.singleton(XRAY), new RadiologyConcepts(resolved).getUuids());
    }
}
