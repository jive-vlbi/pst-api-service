package org.orph2020.pst.apiimpl.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ivoa.dm.ivoa.RealQuantity;
import org.ivoa.dm.proposal.prop.*;
import org.ivoa.vodml.stdtypes.Unit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the technical-goal comparison logic of PlanObsResource. The
 * comparison methods are package-private static so these tests do not need a
 * running Quarkus application or database.
 */
public class PlanObsResourceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private TechnicalGoal goal;
    private JsonNode planObs;
    private JsonNode entry;

    @BeforeEach
    void setup() throws Exception {
        PerformanceParameters performance = new PerformanceParameters();
        performance.setDesiredSensitivity(new RealQuantity(10.0, new Unit("microJansky")));
        performance.setDesiredAngularResolution(new RealQuantity(5.0, new Unit("milliarcsec")));
        performance.setDesiredLargestScale(new RealQuantity(200.0, new Unit("milliarcsec")));
        performance.setRepresentativeSpectralPoint(new RealQuantity(5.0, new Unit("GHz")));

        CorrelatorParameters correlator = new CorrelatorParameters();
        correlator.setFieldOfView(new RealQuantity(1.0, new Unit("arcsec")));

        EVNSpectralLine line = new EVNSpectralLine();
        line.setChannelSensitivity(new RealQuantity(100.0, new Unit("microJansky")));

        goal = new TechnicalGoal();
        goal.setPerformance(performance);
        goal.setCorrelatorParameters(correlator);
        goal.setSpectralLine(List.of(line));

        planObs = mapper.readTree("""
                {"ok": true, "band": "6cm", "frequencyGHz": 5.0, "totalChannels": 512}
                """);

        entry = mapper.readTree("""
                {
                  "ok": true,
                  "spec": "J1230+1223/12:30:49.423 +12:23:28.04 J2000",
                  "sources": ["J1230+1223"],
                  "durationH": 4.0,
                  "thermalNoiseJy": {"J1230+1223": 2e-5},
                  "beamMas": {"J1230+1223": {"bmaj": 8.0, "bmin": 4.0, "pa": 30.0}},
                  "baselinesKm": {"J1230+1223": {"longest": {"stations": "Hh-T6", "length": 9829.9},
                                                "shortest": {"stations": "Ef-Wb", "length": 11.2},
                                                "largestScaleMas": 100.0}},
                  "timeSmearingArcsec": 0.5,
                  "bandwidthSmearingArcsec": 10.0,
                  "sunConstraintDeg": 20.0
                }
                """);
    }

    private static String join(List<String> messages) {
        return String.join("\n", messages);
    }

    @Test
    void goalMismatchWarningsAreReported() {
        List<String> info = new ArrayList<>();
        List<String> warn = new ArrayList<>();
        PlanObsResource.compareGoalToTarget(goal, "J1230+1223", planObs, entry, info, warn);
        String warnings = join(warn);

        assertTrue(warnings.contains("thermal noise"), warnings);
        assertTrue(warnings.contains("synthesized beam"), warnings);
        assertTrue(warnings.contains("largest recoverable scale"), warnings);
        assertTrue(warnings.contains("spectral channel"), warnings);
        assertTrue(warnings.contains("field of view"), warnings);
        assertEquals(5, warn.size());
        assertTrue(join(info).contains("Sun"), join(info));
    }

    @Test
    void matchingValuesProduceNoWarnings() throws Exception {
        // planobs values that all satisfy the goal
        JsonNode good = mapper.readTree("""
                {
                  "ok": true,
                  "spec": "J1230+1223/12:30:49.423 +12:23:28.04 J2000",
                  "sources": ["J1230+1223"],
                  "durationH": 4.0,
                  "thermalNoiseJy": {"J1230+1223": 3e-6},
                  "beamMas": {"J1230+1223": {"bmaj": 3.0, "bmin": 2.0, "pa": 30.0}},
                  "baselinesKm": {"J1230+1223": {"longest": {"stations": "Hh-T6", "length": 9829.9},
                                                "shortest": {"stations": "Ef-Wb", "length": 11.2},
                                                "largestScaleMas": 500.0}},
                  "timeSmearingArcsec": 5.0,
                  "bandwidthSmearingArcsec": 10.0
                }
                """);
        List<String> info = new ArrayList<>();
        List<String> warn = new ArrayList<>();
        PlanObsResource.compareGoalToTarget(goal, "J1230+1223", planObs, good, info, warn);
        assertTrue(warn.isEmpty(), join(warn));
    }

    @Test
    void bandMismatchIsAnError() throws Exception {
        JsonNode wrongBand = mapper.readTree(
                "{\"band\": \"13cm\", \"frequencyGHz\": 2.3}");
        List<String> error = new ArrayList<>();
        PlanObsResource.checkBand(goal, wrongBand, error);
        assertEquals(1, error.size());
        assertTrue(error.get(0).contains("13cm"));
        assertTrue(error.get(0).contains("6cm"));
    }

    @Test
    void matchingBandProducesNoError() {
        List<String> error = new ArrayList<>();
        PlanObsResource.checkBand(goal, planObs, error);
        assertTrue(error.isEmpty());
    }

    @Test
    void scalarThermalNoiseIsHandled() throws Exception {
        // thermalNoiseJy may also be a scalar
        JsonNode scalarNoise = mapper.readTree("""
                {
                  "ok": true, "spec": "J1230+1223", "sources": ["J1230+1223"],
                  "thermalNoiseJy": 2e-5,
                  "beamMas": {"J1230+1223": {"bmaj": 3.0, "bmin": 2.0, "pa": 30.0}},
                  "baselinesKm": {"J1230+1223": {"longest": {"stations": "Hh-T6", "length": 9829.9},
                                                "shortest": {"stations": "Ef-Wb", "length": 11.2},
                                                "largestScaleMas": 500.0}}
                }
                """);
        List<String> warn = new ArrayList<>();
        PlanObsResource.compareGoalToTarget(goal, "J1230+1223", planObs, scalarNoise,
                new ArrayList<>(), warn);
        assertTrue(join(warn).contains("thermal noise"));
    }

    @Test
    void missingTargetWarns() {
        Observation observation = new TargetObservation();
        Target target = new CelestialTarget();
        target.setSourceName("J1230+1223");
        observation.setTarget(target);

        List<String> warn = new ArrayList<>();
        PlanObsResource.checkTargetCoverage(observation, List.of("PHASEREF"), warn);
        assertEquals(1, warn.size());
        assertTrue(warn.get(0).contains("J1230+1223"));

        warn = new ArrayList<>();
        PlanObsResource.checkTargetCoverage(observation, List.of("J1230+1223"), warn);
        assertTrue(warn.isEmpty());
    }
}
