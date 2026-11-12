package org.orph2020.pst.apiimpl.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.ivoa.dm.ivoa.RealQuantity;
import org.ivoa.dm.proposal.prop.*;
import org.ivoa.vodml.stdtypes.Unit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit test for the upstream ProposalDM 0.6.7 -> jive JSON transform used by
 * {@code POST /proposals/import-std}. Runs without the application: proposals
 * are serialized/deserialized directly with the VO-DML mapper.
 */
public class StandardProposalImportMapperTest {

    private static final Unit GHZ = new Unit("GHz");
    private static final Unit MJY = new Unit("milliJansky");

    private static StandardProposalMapper mapper() {
        StandardProposalMapper m = new StandardProposalMapper();
        // the application injects ProposalManagementModel.jsonMapper(), which also
        // resolves proposalManagement: types (e.g. Observatory in homeInstitute)
        m.mapper = org.ivoa.dm.proposal.management.ProposalManagementModel.jsonMapper();
        return m;
    }

    private static ObservingProposal jiveProposal() {
        ObservingProposal p = new ObservingProposal();
        p.setTitle("Standard import test");
        p.setSummary("summary");
        p.setKind(ProposalKind.STANDARD);
        p.setAiAcknowledged(true);
        p.setScientificJustification(new Justification("sci", TextFormats.LATEX));
        p.setTechnicalJustification(new Justification("tech", TextFormats.LATEX));

        // fresh objects all have _id 0 - give each distinct object a unique id
        // per class so the JSON references can be resolved again on import
        Organization org = new Organization();
        org.setXmlId("1");
        org.setName("Org");
        org.setAddress("addr");
        Person person = new Person();
        person.setXmlId("1");
        person.setFullName("P I");
        person.setEMail("pi@unreal.not.email");
        person.setHomeInstitute(org);
        person.setDeleted(false);
        Investigator pi = new Investigator();
        pi.setPerson(person);
        pi.setType(InvestigatorKind.PI);
        pi.setForPhD(false);
        pi.setIsContactAuthor(true);
        p.addToInvestigators(pi);
        Investigator coi = new Investigator();
        Person coiPerson = new Person();
        coiPerson.setXmlId("2");
        coiPerson.setFullName("Co I");
        coiPerson.setEMail("coi@unreal.not.email");
        coiPerson.setHomeInstitute(org);
        coiPerson.setDeleted(false);
        coi.setPerson(coiPerson);
        coi.setType(InvestigatorKind.COI);
        coi.setForPhD(false);
        coi.setIsContactAuthor(false);
        p.addToInvestigators(coi);

        CelestialTarget t1 = new CelestialTarget();
        t1.setXmlId("1");
        t1.setSourceName("src1");
        p.addToTargets(t1);
        CelestialTarget t2 = new CelestialTarget();
        t2.setXmlId("2");
        t2.setSourceName("src2");
        p.addToTargets(t2);

        TargetField field = new TargetField();
        field.setXmlId("1");
        field.setName("field1");
        p.addToFields(field);

        TechnicalGoal tg = new TechnicalGoal();
        tg.setXmlId("1");
        PerformanceParameters pp = new PerformanceParameters();
        pp.setRepresentativeSpectralPoint(new RealQuantity(5.0, GHZ));
        pp.setDesiredSensitivity(new RealQuantity(50.0, MJY));
        tg.setPerformance(pp);
        EVNSpectralLine line = new EVNSpectralLine();
        line.setRestFrequency(new RealQuantity(6.7, GHZ));
        line.setShift(new RealQuantity(0.01, GHZ));
        line.setRange(new RealQuantity(0.002, GHZ));
        line.setResolution(new RealQuantity(0.001, GHZ));
        line.setChannelSensitivity(new RealQuantity(5.0, MJY));
        tg.addToSpectralLine(line);
        p.addToTechnicalGoals(tg);

        TargetObservation obs = new TargetObservation();
        obs.setXmlId("1");
        obs.setTarget(t1);
        obs.setField(field);
        obs.setTechnicalGoal(tg);
        p.addToObservations(obs);

        CalibrationObservation cobs = new CalibrationObservation();
        cobs.setXmlId("2");
        cobs.setTarget(t2);
        cobs.setField(field);
        cobs.setTechnicalGoal(tg);
        cobs.setIntents(List.of(CalibrationTarget_intendedUse.BANDPASS));
        p.addToObservations(cobs);
        return p;
    }

    /** jive proposal -> export-std JSON -> reimport -> jive proposal */
    private ObservingProposal roundTrip(ObservingProposal p) throws Exception {
        StandardProposalMapper m = mapper();
        JsonNode std = m.mapper.readTree(m.exportStandard(p));
        return m.fromStandardModel(std);
    }

    @Test
    void roundTripPreservesStructure() throws Exception {
        ObservingProposal imported = roundTrip(jiveProposal());

        assertEquals("Standard import test", imported.getTitle());
        assertTrue(imported.getAiAcknowledged(), "aiAcknowledged should default to true");
        assertEquals(2, imported.getTargets().size());
        assertEquals(2, imported.getObservations().size());
        assertEquals(2, imported.getInvestigators().size());
        assertTrue(imported.getInvestigators().get(0).getIsContactAuthor(),
                "first PI should be contact author");
        assertFalse(imported.getInvestigators().get(1).getIsContactAuthor());
        assertFalse(imported.getInvestigators().get(0).getPerson().getDeleted());
    }

    @Test
    void spectrumBecomesSpectralLine() throws Exception {
        ObservingProposal imported = roundTrip(jiveProposal());

        List<EVNSpectralLine> lines = imported.getTechnicalGoals().get(0).getSpectralLine();
        assertEquals(1, lines.size());
        EVNSpectralLine line = lines.get(0);
        // export made the window restFrequency +/- range/2, so range is recovered
        assertEquals(6.7, line.getRestFrequency().getValue(), 1e-9);
        assertEquals(0.002, line.getRange().getValue(), 1e-9);
        assertEquals(0.001, line.getResolution().getValue(), 1e-9);
        // shift has no upstream equivalent - zero placeholder
        assertEquals(0.0, line.getShift().getValue(), 1e-12);
        // channelSensitivity comes from the goal's desiredSensitivity
        assertEquals(50.0, line.getChannelSensitivity().getValue(), 1e-9);
        assertEquals("milliJansky", line.getChannelSensitivity().getUnit().value());
    }

    @Test
    void targetObservationBecomesVlbi() throws Exception {
        ObservingProposal imported = roundTrip(jiveProposal());
        assertTrue(imported.getObservations().stream()
                        .anyMatch(o -> o instanceof VlbiObservation),
                "imported non-calibration observations should be VlbiObservation");
    }

    @Test
    void intentBecomesIntents() throws Exception {
        ObservingProposal imported = roundTrip(jiveProposal());
        CalibrationObservation cobs = (CalibrationObservation) imported.getObservations().stream()
                .filter(o -> o instanceof CalibrationObservation).findFirst().orElseThrow();
        assertEquals(List.of(CalibrationTarget_intendedUse.BANDPASS), cobs.getIntents());
    }

    @Test
    void multiTargetObservationSplits() throws Exception {
        StandardProposalMapper m = mapper();
        JsonNode std = m.mapper.readTree(m.exportStandard(jiveProposal()));
        // give the TargetObservation a second target reference
        ObjectNode obs = (ObjectNode) std.withArray("observations").get(0);
        JsonNode secondTargetId = std.withArray("targets").get(1).get("_id");
        ((com.fasterxml.jackson.databind.node.ArrayNode) obs.get("target")).add(secondTargetId);

        ObservingProposal imported = m.fromStandardModel(std);
        assertEquals(3, imported.getObservations().size(),
                "two-target observation should have been split");
    }

    @Test
    void unsupportedIntentDropped() throws Exception {
        StandardProposalMapper m = mapper();
        JsonNode std = m.mapper.readTree(m.exportStandard(jiveProposal()));
        for (JsonNode o : std.withArray("observations")) {
            if ("proposal:CalibrationObservation".equals(o.path("@type").asText())) {
                ((ObjectNode) o).put("intent", "Pointing");
            }
        }
        ObservingProposal imported = m.fromStandardModel(std);
        CalibrationObservation cobs = (CalibrationObservation) imported.getObservations().stream()
                .filter(o -> o instanceof CalibrationObservation).findFirst().orElseThrow();
        assertTrue(cobs.getIntents() == null || cobs.getIntents().isEmpty(),
                "unsupported intent literal should have been dropped");
    }

    @Test
    void wrappedProposalUnwrapped() throws Exception {
        StandardProposalMapper m = mapper();
        JsonNode std = m.mapper.readTree(m.exportStandard(jiveProposal()));
        ObjectNode wrapped = m.mapper.createObjectNode();
        wrapped.set("proposal", std);
        ObservingProposal imported = m.fromStandardModel(wrapped);
        assertEquals("Standard import test", imported.getTitle());
    }

    /**
     * Shape taken from a real upstream 0.6.7 export: a proposalManagement:Observatory
     * homeInstitute, empty ivoid/wikiId objects, a numeric coordSys reference and
     * an empty spectrum array.
     */
    private static final String REAL_WORLD_UPSTREAM_JSON = """
            {
              "@type" : "proposal:ObservingProposal",
              "_id" : 801,
              "title" : "abc",
              "summary" : "bcd",
              "scientificJustification" : { "_id" : 801, "text" : " fsdfdsfsd", "format" : "latex" },
              "technicalJustification" : { "_id" : 802, "text" : " ", "format" : "latex" },
              "investigators" : [ {
                "_id" : 1552,
                "person" : { "_id" : 51, "fullName" : "Foo Bar", "eMail" : "eldering@jive.nl",
                  "homeInstitute" : { "@type" : "proposalManagement:Observatory", "_id" : 3,
                    "name" : "Nordic Optical Telescope", "address" : "on earth",
                    "ivoid" : { "value" : "ivo://obs/anobs" },
                    "homePage" : "https://www.not.iac.es",
                    "telescopes" : [ { "@type" : "proposalManagement:Telescope", "_id" : 1, "name" : "NOT" } ],
                    "instruments" : [ { "_id" : 1, "name" : "ALFOSC", "kind" : "continuum" } ],
                    "backends" : [ { "_id" : 1, "name" : "standard pipeline", "parallel" : true } ]
                  }
                },
                "type" : "PI", "forPhD" : false
              }, {
                "_id" : 851,
                "person" : { "_id" : 101, "fullName" : "Bob-test1 Eldering", "eMail" : "eldering@jive.eu",
                  "homeInstitute" : { "@type" : "proposal:Organization", "_id" : 202,
                    "name" : "Caltech", "address" : "United States", "ivoid" : { }, "wikiId" : { } },
                  "orcidId" : { "value" : "56789" }
                },
                "type" : "PI"
              } ],
              "kind" : "Standard",
              "supportingDocuments" : [ { "_id" : 1851, "title" : "compiledJustification.pdf", "location" : "/x/y.pdf" } ],
              "targets" : [ {
                "@type" : "proposal:CelestialTarget", "_id" : 2558, "sourceName" : "3C395",
                "sourceCoordinates" : { "@type" : "coords:EquatorialPoint",
                  "coordSys" : { "@type" : "coords:SpaceSys", "_id" : 1,
                    "frame" : { "@type" : "coords:SpaceFrame", "_id" : 1,
                      "refPosition" : { "@type" : "coords:StdRefLocation", "_id" : 1, "position" : "BARYCENTER" },
                      "spaceRefFrame" : "ICRS" } },
                  "lon" : { "@type" : "ivoa:RealQuantity", "unit" : { "value" : "degrees" }, "value" : -74.26 },
                  "lat" : { "@type" : "ivoa:RealQuantity", "unit" : { "value" : "degrees" }, "value" : 31.99 } },
                "positionEpoch" : { "value" : "J2000.0" }
              }, {
                "@type" : "proposal:CelestialTarget", "_id" : 2559, "sourceName" : "J1848+3219",
                "sourceCoordinates" : { "@type" : "coords:EquatorialPoint", "coordSys" : 1,
                  "lon" : { "@type" : "ivoa:RealQuantity", "unit" : { "value" : "degrees" }, "value" : -77.9 },
                  "lat" : { "@type" : "ivoa:RealQuantity", "unit" : { "value" : "degrees" }, "value" : 32.3 } },
                "positionEpoch" : { "value" : "J2000.0" }
              } ],
              "fields" : [ { "@type" : "proposal:TargetField", "_id" : 2501, "name" : "3C395" } ],
              "technicalGoals" : [ {
                "_id" : 2201,
                "performance" : { "_id" : 2452,
                  "desiredSensitivity" : { "@type" : "ivoa:RealQuantity", "unit" : { "value" : "microJansky" }, "value" : 1.0 },
                  "representativeSpectralPoint" : { "@type" : "ivoa:RealQuantity", "unit" : { "value" : "GHz" }, "value" : 0.33 } },
                "spectrum" : [ ]
              } ],
              "observations" : [ {
                "@type" : "proposal:TargetObservation", "_id" : 2451,
                "target" : [ 2558 ], "field" : 2501, "technicalGoal" : 2201
              } ]
            }
            """;

    @Test
    void realWorldUpstreamFileDeserializes() throws Exception {
        StandardProposalMapper m = mapper();
        ObservingProposal imported = m.fromStandardModel(m.mapper.readTree(REAL_WORLD_UPSTREAM_JSON));

        assertEquals("abc", imported.getTitle());
        assertTrue(imported.getAiAcknowledged(), "aiAcknowledged should default to true");
        assertEquals(2, imported.getInvestigators().size());
        assertTrue(imported.getInvestigators().get(0).getIsContactAuthor(),
                "first PI should be contact author");
        assertFalse(imported.getInvestigators().get(1).getIsContactAuthor());
        assertEquals(1, imported.getObservations().size());
        // shared coordSys reference resolves to the same object
        List<Target> targets = imported.getTargets();
        assertSame(((CelestialTarget) targets.get(0)).getSourceCoordinates().getCoordSys(),
                ((CelestialTarget) targets.get(1)).getSourceCoordinates().getCoordSys());
    }

    @Test
    void mixedUnitsConvertToSmallest() throws Exception {
        StandardProposalMapper m = mapper();
        JsonNode std = m.mapper.readTree(m.exportStandard(jiveProposal()));
        ObjectNode window = (ObjectNode) std.withArray("technicalGoals").get(0)
                .withArray("spectrum").get(0);
        ObjectNode setup = (ObjectNode) window.get("spectralWindowSetup");
        // export gives start 6.699 GHz, end 6.701 GHz; express end in MHz
        ObjectNode end = (ObjectNode) setup.get("end");
        end.putObject("unit").put("value", "MHz");
        end.put("value", 6701.0);
        // drop the expected lines so the rest frequency comes from the window mean
        window.set("expectedSpectralLine", m.mapper.createArrayNode());

        ObservingProposal imported = m.fromStandardModel(std);
        EVNSpectralLine line = imported.getTechnicalGoals().get(0).getSpectralLine().get(0);
        // differing units are converted to the smaller unit
        assertEquals("MHz", line.getRange().getUnit().value());
        assertEquals(2.0, line.getRange().getValue(), 1e-9);
        // mean of 6699 MHz and 6701 MHz
        assertEquals("MHz", line.getRestFrequency().getUnit().value());
        assertEquals(6700.0, line.getRestFrequency().getValue(), 1e-6);
    }

    @Test
    void missingDesiredSensitivityDefaultsToZero() throws Exception {
        ObservingProposal p = jiveProposal();
        p.getTechnicalGoals().get(0).getPerformance().setDesiredSensitivity(null);
        ObservingProposal imported = roundTrip(p);
        EVNSpectralLine line = imported.getTechnicalGoals().get(0).getSpectralLine().get(0);
        assertEquals(0.0, line.getChannelSensitivity().getValue(), 1e-12);
        assertEquals("milliJansky", line.getChannelSensitivity().getUnit().value());
    }
}
