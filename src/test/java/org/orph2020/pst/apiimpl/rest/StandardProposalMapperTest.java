package org.orph2020.pst.apiimpl.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.ivoa.dm.ivoa.RealQuantity;
import org.ivoa.dm.proposal.prop.*;
import org.ivoa.vodml.stdtypes.Unit;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit test for the jive -> upstream ProposalDM 0.6.7 JSON transform.
 * Does not need a running application: it constructs a proposal directly with the
 * model classes, serializes it with the VO-DML mapper and checks the transformed
 * output against the upstream JSON schema.
 */
public class StandardProposalMapperTest {

    private static final Unit GHZ = new Unit("GHz");

    private static JsonSchema upstreamSchema() throws Exception {
        JsonSchemaFactory factory = JsonSchemaFactory
                .builder(JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012))
                // the schema refers to the imported models via absolute URIs - map them to test resources
                .schemaMappers(sm -> sm.mapPrefix("https://ivoa.net/dm/", "classpath:/stdmodel/"))
                .build();
        try (InputStream in = StandardProposalMapperTest.class
                .getResourceAsStream("/stdmodel/proposaldm.vo-dml.json")) {
            return factory.getSchema(in);
        }
    }

    private static Set<ValidationMessage> validateUpstream(JsonNode proposalNode, ObjectMapper mapper)
            throws Exception {
        // validate the proposal as content of the model document
        ObjectNode doc = mapper.createObjectNode();
        ObjectNode pm = doc.putObject("ProposalModel");
        pm.withArray("content").add(proposalNode);
        return upstreamSchema().validate(doc);
    }

    private static ObservingProposal jiveProposal() {
        ObservingProposal p = new ObservingProposal();
        p.setTitle("Standard mapping test");
        p.setSummary("summary");
        p.setKind(ProposalKind.STANDARD);
        p.setAiAcknowledged(true);
        p.setScientificJustification(new Justification("sci", TextFormats.LATEX));
        p.setTechnicalJustification(new Justification("tech", TextFormats.LATEX));
        p.setEMerlin(new ExtraRequirementJustification(true, "em"));
        p.setEVlbi(new ExtraRequirementJustification(false, ""));
        p.setTriggered(new ExtraRequirementJustification(true, "trig"));
        p.setRequestedResources(List.of(new RequestedResources("rr", "cfg")));

        Organization org = new Organization();
        org.setName("Org");
        org.setAddress("addr");
        org.setRorId(new RorId("https://ror.org/abc"));
        Person person = new Person();
        person.setFullName("P I");
        person.setEMail("pi@unreal.not.email");
        person.setHomeInstitute(org);
        person.setDeleted(false);
        Investigator inv = new Investigator();
        inv.setPerson(person);
        inv.setType(InvestigatorKind.PI);
        inv.setForPhD(false);
        inv.setIsContactAuthor(true);
        p.addToInvestigators(inv);

        CelestialTarget science = new CelestialTarget();
        science.setSourceName("src1");
        p.addToTargets(science);
        CelestialTarget cal1 = new CelestialTarget();
        cal1.setSourceName("cal1");
        p.addToTargets(cal1);
        CelestialTarget cal2 = new CelestialTarget();
        cal2.setSourceName("cal2");
        p.addToTargets(cal2);

        TargetField field = new TargetField();
        field.setName("field1");
        p.addToFields(field);

        TechnicalGoal tg = new TechnicalGoal();
        PerformanceParameters pp = new PerformanceParameters();
        pp.setRepresentativeSpectralPoint(new RealQuantity(5.0, GHZ));
        tg.setPerformance(pp);
        CorrelatorParameters cp = new CorrelatorParameters();
        cp.setDoCrossHands(true);
        tg.setCorrelatorParameters(cp);
        EVNSpectralLine line = new EVNSpectralLine();
        line.setRestFrequency(new RealQuantity(6.7, GHZ));
        line.setShift(new RealQuantity(0.01, GHZ));
        line.setRange(new RealQuantity(0.002, GHZ));
        line.setResolution(new RealQuantity(0.001, GHZ));
        tg.addToSpectralLine(line);
        p.addToTechnicalGoals(tg);

        TargetObservation obs = new TargetObservation();
        obs.setTarget(science);
        obs.setField(field);
        obs.setTechnicalGoal(tg);
        obs.setMonitoring(new Monitoring(3, "weekly"));
        obs.setRequestedResources(new RequestedResources("rr2", "cfg2"));
        p.addToObservations(obs);

        CalibrationObservation cobs = new CalibrationObservation();
        cobs.setTarget(cal1);
        cobs.setField(field);
        cobs.setTechnicalGoal(tg);
        cobs.setIntents(List.of(CalibrationTarget_intendedUse.BANDPASS,
                CalibrationTarget_intendedUse.FRINGEFINDER));
        p.addToObservations(cobs);

        VlbiObservation vobs = new VlbiObservation();
        vobs.setTarget(science);
        vobs.setField(field);
        vobs.setTechnicalGoal(tg);
        vobs.setPhaseReference(List.of(cal1));
        vobs.setCheckSource(List.of(cal2));
        CelestialTarget mpc = new CelestialTarget();
        mpc.setSourceName("mpc1");
        vobs.setMultiPhaseCenter(List.of(mpc));
        p.addToObservations(vobs);
        return p;
    }

    @Test
    void transformConformsToUpstreamSchema() throws Exception {
        StandardProposalMapper mapper = new StandardProposalMapper();
        mapper.mapper = ProposalModel.jsonMapper();

        JsonNode out = mapper.mapper.readTree(mapper.exportStandard(jiveProposal()));

        Set<ValidationMessage> errors = validateUpstream(out, mapper.mapper);
        assertTrue(errors.isEmpty(),
                "transformed proposal does not conform to upstream 0.6.7 schema: " + errors);
    }

    @Test
    void transformRemovesJiveOnlyContent() throws Exception {
        StandardProposalMapper mapper = new StandardProposalMapper();
        mapper.mapper = ProposalModel.jsonMapper();

        JsonNode out = mapper.mapper.readTree(mapper.exportStandard(jiveProposal()));
        String json = out.toString();

        // jive-only fields must be gone
        for (String f : new String[]{"aiAcknowledged", "requestedResources", "eMerlin",
                "eVlbi", "triggered", "isContactAuthor", "deleted", "rorId",
                "monitoring", "correlatorParameters", "spectralLine", "intents",
                "phaseReference", "checkSource", "multiPhaseCenter"}) {
            assertFalse(json.contains(f), "output still contains " + f);
        }
        // jive-only type names must be gone
        for (String t : new String[]{"proposal:VlbiObservation", "proposal:EVNSpectralLine",
                "proposal:CorrelatorParameters", "proposal:RequestedResources",
                "proposal:Monitoring", "proposal:ExtraRequirementJustification",
                "proposal:ArchivedPerson", "proposal:Fringefinder"}) {
            assertFalse(json.contains(t), "output still contains " + t);
        }
    }

    @Test
    void vlbiObservationSplitsIntoTargetAndCalibration() throws Exception {
        StandardProposalMapper mapper = new StandardProposalMapper();
        mapper.mapper = ProposalModel.jsonMapper();

        JsonNode out = mapper.mapper.readTree(mapper.exportStandard(jiveProposal()));

        ArrayNode observations = (ArrayNode) out.get("observations");
        long targetObs = 0, calibObs = 0;
        for (JsonNode o : observations) {
            String t = o.path("@type").asText();
            if ("proposal:TargetObservation".equals(t)) targetObs++;
            if ("proposal:CalibrationObservation".equals(t)) calibObs++;
            // upstream target is a list of references
            assertTrue(o.path("target").isArray() || o.path("target").isMissingNode());
        }
        // original TargetObservation + converted VlbiObservation
        assertEquals(2, targetObs);
        // original CalibrationObservation + the synthesized one for the VLBI calibrator targets
        assertEquals(2, calibObs);
    }

    @Test
    void spectralLineBecomesSpectrum() throws Exception {
        StandardProposalMapper mapper = new StandardProposalMapper();
        mapper.mapper = ProposalModel.jsonMapper();

        JsonNode out = mapper.mapper.readTree(mapper.exportStandard(jiveProposal()));
        JsonNode tg = out.get("technicalGoals").get(0);

        assertTrue(tg.has("spectrum"), "spectrum missing");
        assertFalse(tg.has("spectralLine"));
        JsonNode window = tg.get("spectrum").get(0);
        assertEquals("proposal:ScienceSpectralWindow", window.path("@type").asText());
        assertTrue(window.has("spectralWindowSetup"));
        assertTrue(window.has("expectedSpectralLine"));
    }

}
