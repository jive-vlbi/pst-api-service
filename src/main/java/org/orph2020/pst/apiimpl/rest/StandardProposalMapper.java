package org.orph2020.pst.apiimpl.rest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.ivoa.dm.proposal.prop.ObservingProposal;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rewrites the JSON serialization of an {@link ObservingProposal} from the local
 * JIVE-extended ProposalDM (<version>-jive) to the standard upstream IVOA ProposalDM
 * 0.6.7 JSON shape.
 *
 * The transformation operates on the JSON tree (rather than on model objects)
 * because the two versions of the data model share the same Java package names
 * and so cannot coexist on one classpath. The JSON emitted by the VO-DML mapper
 * uses vodml-ids for {@code @type} names, so nodes that are identical in both
 * versions of the model pass through unchanged.
 *
 * The differences handled here (jive -> 0.6.7, for export):
 *  - drop jive-only members: aiAcknowledged, requestedResources, eMerlin, eVlbi,
 *    triggered (AbstractProposal); isContactAuthor (Investigator); deleted (Person);
 *    rorId (Organization); monitoring, requestedResources (Observation);
 *    correlatorParameters (TechnicalGoal)
 *  - Observation.target: single reference -> single element array
 *  - CalibrationObservation.intents -> single intent (dropping the jive-only
 *    'Fringefinder' literal)
 *  - TechnicalGoal.spectralLine (EVNSpectralLine) -> spectrum (ScienceSpectralWindow)
 *  - VlbiObservation -> TargetObservation; its extra targets (multiPhaseCenter,
 *    phaseReference, checkSource) are moved to a synthesized CalibrationObservation
 *  - ArchivedPerson -> Person (defensive; should not occur inside a proposal)
 *
 * The reverse direction (0.6.7 -> jive, for import) additionally:
 *  - Observation.target: array of references -> single reference; an observation
 *    listing multiple targets is cloned once per target
 *  - CalibrationObservation.intent -> intents (single element list); upstream-only
 *    literals (Atmospheric, Pointing, Focus, Delay) are dropped
 *  - TechnicalGoal.spectrum (ScienceSpectralWindow) -> spectralLine (EVNSpectralLine);
 *    required members with no upstream equivalent are synthesized
 *  - jive-required members absent upstream are defaulted: aiAcknowledged=true,
 *    Person.deleted=false, Investigator.isContactAuthor=true for the first PI
 *    (false otherwise), EVNSpectralLine.channelSensitivity from the enclosing
 *    TechnicalGoal's performance.desiredSensitivity
 *  - TargetObservation is not used in the jive model - imported non-calibration
 *    observations become VlbiObservation (with empty phaseReference/checkSource/
 *    multiPhaseCenter lists)
 */
@ApplicationScoped
public class StandardProposalMapper {

    private static final Logger logger = Logger.getLogger(StandardProposalMapper.class);

    private static final String TYPE = "@type";
    private static final String VLBI_OBSERVATION = "proposal:VlbiObservation";
    private static final String TARGET_OBSERVATION = "proposal:TargetObservation";
    private static final String CALIBRATION_OBSERVATION = "proposal:CalibrationObservation";
    private static final String ARCHIVED_PERSON = "proposal:ArchivedPerson";
    private static final String PERSON = "proposal:Person";
    private static final String SCIENCE_SPECTRAL_WINDOW = "proposal:ScienceSpectralWindow";
    private static final String EXPECTED_SPECTRAL_LINE = "proposal:ExpectedSpectralLine";

    /** jive-only field names that are simply removed wherever they occur */
    private static final Set<String> JIVE_ONLY_FIELDS = Set.of(
            "aiAcknowledged", "requestedResources", "eMerlin", "eVlbi", "triggered",
            "isContactAuthor", "deleted", "rorId", "monitoring", "correlatorParameters");

    /** upstream 0.6.7 proposal-model type names, used for a final sanity check */
    private static final Set<String> UPSTREAM_TYPES = Set.of(
            "proposal:AbstractProposal", "proposal:ObservingProposal", "proposal:RelatedProposal",
            "proposal:Person", "proposal:Investigator", "proposal:Organization",
            "proposal:Justification", "proposal:SupportingDocument", "proposal:Target",
            "proposal:CelestialTarget", "proposal:SolarSystemTarget", "proposal:Field",
            "proposal:TargetField", "proposal:Point", "proposal:Polygon", "proposal:Ellipse",
            "proposal:ObservingConstraint", "proposal:TimingConstraint", "proposal:TimingWindow",
            "proposal:SimultaneityConstraint", "proposal:PointingConstaint",
            "proposal:ScienceSpectralWindow", "proposal:ExpectedSpectralLine",
            "proposal:PerformanceParameters", "proposal:Observation", "proposal:TargetObservation",
            "proposal:CalibrationObservation", "proposal:TechnicalGoal",
            "proposal:SpectralWindowSetup", "proposal:WikiDataId");

    /** jive proposal-model type names: upstream types plus the jive extensions */
    private static final Set<String> JIVE_TYPES = new HashSet<>(UPSTREAM_TYPES);
    static {
        JIVE_TYPES.addAll(Set.of(
                "proposal:ArchivedPerson", "proposal:CorrelatorParameters", "proposal:EVNSpectralLine",
                "proposal:ExtraRequirementJustification", "proposal:Monitoring", "proposal:PulsarGate",
                "proposal:RequestedResources", "proposal:RorId", "proposal:VlbiObservation"));
    }

    /** CalibrationTarget_intendedUse literals that exist in the jive model */
    private static final Set<String> JIVE_CALIBRATION_INTENTS = Set.of(
            "Amplitude", "Bandpass", "Polarization", "Fringefinder");

    /**
     * Scale factor of a unit relative to a canonical base unit, per physical
     * dimension. Two units can only be combined when their dimensions match.
     */
    private record UnitScale(String dim, double factor) {}

    /**
     * Known units and their scale factors. SI-prefixed forms (n, u/&micro;, m, k,
     * M, G, T) of Jy, Hz and s, plus the usual angular units (canonical: arcsec).
     */
    private static final Map<String, UnitScale> UNIT_SCALES = new HashMap<>();
    static {
        String[] prefixes = {"n", "u", "µ", "m", "", "k", "M", "G", "T"};
        double[] factors =  {1e-9, 1e-6, 1e-6, 1e-3, 1.0, 1e3, 1e6, 1e9, 1e12};
        String[][] dims = {{"Jy", "flux"}, {"Hz", "freq"}, {"s", "time"}};
        for (String[] d : dims) {
            for (int i = 0; i < prefixes.length; i++) {
                UNIT_SCALES.put(prefixes[i] + d[0], new UnitScale(d[1], factors[i]));
            }
        }
        UNIT_SCALES.put("microJansky", UNIT_SCALES.get("uJy"));
        UNIT_SCALES.put("milliJansky", UNIT_SCALES.get("mJy"));
        // angular units (canonical: arcsec); 1 rad = 3600*180/pi arcsec
        double radInArcsec = 3600.0 * 180.0 / Math.PI;
        UNIT_SCALES.put("uas", new UnitScale("angle", 1e-6));
        UNIT_SCALES.put("µas", new UnitScale("angle", 1e-6));
        UNIT_SCALES.put("microarcsec", new UnitScale("angle", 1e-6));
        UNIT_SCALES.put("mas", new UnitScale("angle", 1e-3));
        UNIT_SCALES.put("milliarcsec", new UnitScale("angle", 1e-3));
        UNIT_SCALES.put("arcsec", new UnitScale("angle", 1.0));
        UNIT_SCALES.put("arcmin", new UnitScale("angle", 60.0));
        UNIT_SCALES.put("deg", new UnitScale("angle", 3600.0));
        UNIT_SCALES.put("degree", new UnitScale("angle", 3600.0));
        UNIT_SCALES.put("degrees", new UnitScale("angle", 3600.0));
        UNIT_SCALES.put("mrad", new UnitScale("angle", radInArcsec / 1000));
        UNIT_SCALES.put("rad", new UnitScale("angle", radInArcsec));
    }

    @Inject
    ObjectMapper mapper;

    /**
     * Serialize the given proposal and rewrite it to the upstream ProposalDM 0.6.7 JSON shape.
     * @return the transformed JSON as a string
     */
    public String exportStandard(ObservingProposal proposal) {
        ObjectNode root = mapper.valueToTree(proposal);
        toStandardModel(root);
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new jakarta.ws.rs.WebApplicationException(e.getMessage(), 422);
        }
    }

    /**
     * In-place rewrite of a serialized proposal JSON tree to the upstream model shape.
     */
    void toStandardModel(ObjectNode proposal) {
        transformInvestigators(proposal.withArray("investigators"));
        transformTechnicalGoals(proposal.withArray("technicalGoals"));
        transformObservations(proposal);
        stripJiveFields(proposal);
        checkTypes(proposal, UPSTREAM_TYPES);
    }

    /**
     * Recursively remove jive-only members from the tree.
     */
    private void stripJiveFields(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            JIVE_ONLY_FIELDS.forEach(obj::remove);
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                stripJiveFields(it.next().getValue());
            }
        } else if (node instanceof ArrayNode arr) {
            arr.forEach(this::stripJiveFields);
        }
    }

    private void transformInvestigators(ArrayNode investigators) {
        for (JsonNode inv : investigators) {
            if (inv instanceof ObjectNode i && i.get("person") instanceof ObjectNode person
                    && ARCHIVED_PERSON.equals(person.path(TYPE).asText())) {
                // map to a plain Person, keeping what the upstream type has
                person.put(TYPE, PERSON);
                person.remove("address");
                person.remove("currentPerson");
            }
        }
    }

    private void transformTechnicalGoals(ArrayNode technicalGoals) {
        for (JsonNode tg : technicalGoals) {
            if (tg instanceof ObjectNode goal && goal.get("spectralLine") instanceof ArrayNode lines) {
                ArrayNode spectrum = mapper.createArrayNode();
                for (JsonNode line : lines) {
                    spectrum.add(toScienceSpectralWindow((ObjectNode) line));
                }
                goal.remove("spectralLine");
                goal.set("spectrum", spectrum);
            } else if (tg instanceof ObjectNode goal) {
                // upstream requires 'spectrum' to be present
                goal.set("spectrum", mapper.createArrayNode());
            }
        }
    }

    /**
     * EVNSpectralLine {restFrequency, shift, range, resolution} ->
     * ScienceSpectralWindow {spectralWindowSetup, expectedSpectralLine[]}.
     * The spectral window is approximated as restFrequency +/- range/2.
     */
    private ObjectNode toScienceSpectralWindow(ObjectNode evnLine) {
        ObjectNode window = mapper.createObjectNode();
        window.put(TYPE, SCIENCE_SPECTRAL_WINDOW);

        ObjectNode setup = mapper.createObjectNode();
        JsonNode rest = evnLine.get("restFrequency");
        JsonNode range = evnLine.get("range");
        setup.set("start", shiftedQuantity(rest, range, -0.5));
        setup.set("end", shiftedQuantity(rest, range, 0.5));
        if (evnLine.get("resolution") != null) {
            setup.set("spectralResolution", evnLine.get("resolution"));
        }
        setup.put("isSkyFrequency", true);
        setup.put("polarization", "I");
        window.set("spectralWindowSetup", setup);

        ArrayNode expected = mapper.createArrayNode();
        ObjectNode line = mapper.createObjectNode();
        line.put(TYPE, EXPECTED_SPECTRAL_LINE);
        if (rest != null) {
            line.set("restFrequency", rest);
        }
        // upstream requires splatalogId and description - no equivalents exist in the jive model
        line.set("splatalogId", mapper.createObjectNode().put("value", ""));
        line.put("description", "");
        expected.add(line);
        window.set("expectedSpectralLine", expected);
        return window;
    }

    /**
     * a + factor * b as a RealQuantity node. When the units differ the values
     * are converted to the smaller of the two units, which also becomes the
     * result unit. Falls back to a copy of a when the units are incompatible
     * or values are missing.
     */
    private JsonNode shiftedQuantity(JsonNode a, JsonNode b, double factor) {
        String unit = a != null && b != null ? commonUnit(a, b) : null;
        if (unit != null) {
            return quantity(valueIn(a, unit) + factor * valueIn(b, unit), unit);
        }
        if (a != null && b != null) {
            logger.warn("std model mapping: quantities have incompatible units, returning a unshifted");
        }
        return a == null ? mapper.nullNode() : a.deepCopy();
    }

    private void transformObservations(ObjectNode proposal) {
        ArrayNode observations = proposal.withArray("observations");
        List<ObjectNode> extraObservations = new ArrayList<>();

        for (JsonNode n : observations) {
            if (!(n instanceof ObjectNode obs)) {
                continue;
            }
            // upstream Observation.target is a list of references
            JsonNode target = obs.get("target");
            if (target != null && !target.isArray()) {
                obs.set("target", mapper.createArrayNode().add(target));
            }

            String type = obs.path(TYPE).asText();
            if (VLBI_OBSERVATION.equals(type)) {
                toTargetObservation(proposal, obs, extraObservations);
            } else if (CALIBRATION_OBSERVATION.equals(type)) {
                toSingleIntent(obs);
            }
        }
        extraObservations.forEach(observations::add);
    }

    /**
     * Rewrite a VlbiObservation as a TargetObservation. Its VLBI-specific calibration 
     * targets (phaseReference and checkSource) are gathered into a synthesized 
     * CalibrationObservation appended to the proposal's observations; multiPhaseCenter 
     * entries are composition objects, so they are additionally moved into the proposal's 
     * targets list to be referenceable.
     */
    private void toTargetObservation(ObjectNode proposal, ObjectNode obs,
                                     List<ObjectNode> extraObservations) {
        obs.put(TYPE, TARGET_OBSERVATION);

        ArrayNode calibratorTargets = mapper.createArrayNode();
        for (String refField : List.of("phaseReference", "checkSource")) {
            if (obs.get(refField) instanceof ArrayNode refs) {
                refs.forEach(calibratorTargets::add);
                obs.remove(refField);
            }
        }
        if (obs.get("multiPhaseCenter") instanceof ArrayNode mpc && !mpc.isEmpty()) {
            ArrayNode proposalTargets = proposal.withArray("targets");
            for (JsonNode t : mpc) {
                proposalTargets.add(t);
            }
            obs.remove("multiPhaseCenter");
        }

        if (!calibratorTargets.isEmpty()) {
            ObjectNode calib = mapper.createObjectNode();
            calib.put(TYPE, CALIBRATION_OBSERVATION);
            // 'intent' is required in the upstream model; "Phase" is the closest
            // standard meaning for phase-reference/check-source calibrators
            calib.put("intent", "Phase");
            calib.set("target", calibratorTargets);
            if (obs.get("field") != null) {
                calib.set("field", obs.get("field"));
            }
            if (obs.get("technicalGoal") != null) {
                calib.set("technicalGoal", obs.get("technicalGoal"));
            }
            if (obs.get("constraints") != null) {
                calib.set("constraints", obs.get("constraints").deepCopy());
            }
            extraObservations.add(calib);
        }
    }

    /**
     * jive CalibrationObservation.intents (list) -> upstream intent (single).
     * The jive-only 'Fringefinder' literal has no upstream equivalent and is dropped.
     */
    private void toSingleIntent(ObjectNode obs) {
        if (obs.get("intents") instanceof ArrayNode intents) {
            obs.remove("intents");
            for (JsonNode intent : intents) {
                if (!"Fringefinder".equals(intent.asText())) {
                    obs.set("intent", intent);
                    return;
                }
            }
        }
    }

    /**
     * Warn about any remaining @type values that do not exist in the target model.
     */
    private void checkTypes(JsonNode node, Set<String> allowedTypes) {
        if (node instanceof ObjectNode obj) {
            String type = obj.path(TYPE).asText(null);
            if (type != null && type.startsWith("proposal:") && !allowedTypes.contains(type)) {
                logger.warnf("std model mapping: type %s does not exist in the target model", type);
            }
            obj.forEach(n -> checkTypes(n, allowedTypes));
        } else if (node instanceof ArrayNode arr) {
            arr.forEach(n -> checkTypes(n, allowedTypes));
        }
    }

    //********************** upstream 0.6.7 -> jive (import) ********************

    /**
     * Rewrite an upstream ProposalDM 0.6.7 serialized proposal to the jive model
     * JSON shape and deserialize it.
     * @param input either a bare proposal object, a {@code {"proposal": {...}}}
     *              wrapper, or a {@code {"ProposalModel": {...}}} document
     * @return the proposal as a jive {@link ObservingProposal}
     */
    public ObservingProposal fromStandardModel(JsonNode input) {
        ObjectNode root = unwrap(input);
        toJiveModel(root);
        try {
            return mapper.treeToValue(root, ObservingProposal.class);
        } catch (JsonProcessingException e) {
            throw new jakarta.ws.rs.WebApplicationException(
                    "cannot map standard ProposalDM JSON to the jive model: " + e.getMessage(), 422);
        }
    }

    /**
     * Descend into wrapper objects until a proposal node is found.
     */
    private ObjectNode unwrap(JsonNode input) {
        JsonNode node = input;
        for (int i = 0; i < 4 && node instanceof ObjectNode obj && !obj.has(TYPE); i++) {
            JsonNode next = obj.get("proposal");
            if (next == null && obj.get("ProposalModel") instanceof ObjectNode model) {
                next = model.get("content");
                if (next instanceof ArrayNode content) {
                    // take the first proposal-looking entry
                    next = content.isEmpty() ? null : content.get(0);
                }
            }
            if (next == null) {
                break;
            }
            node = next;
        }
        if (!(node instanceof ObjectNode proposal)) {
            throw new jakarta.ws.rs.WebApplicationException("no proposal found in input", 400);
        }
        return proposal;
    }

    /**
     * In-place rewrite of an upstream 0.6.7 proposal JSON tree to the jive model shape.
     */
    void toJiveModel(ObjectNode proposal) {
        transformObservationsToJive(proposal.withArray("observations"));
        transformTechnicalGoalsToJive(proposal.withArray("technicalGoals"));
        injectJiveDefaults(proposal);
        checkTypes(proposal, JIVE_TYPES);
    }

    /**
     * upstream Observation.target (array of references) -> jive single reference.
     * An observation that lists several targets is replaced by one clone per target.
     * CalibrationObservation.intent -> intents, keeping only literals jive knows.
     */
    private void transformObservationsToJive(ArrayNode observations) {
        List<ObjectNode> expanded = new ArrayList<>();
        for (JsonNode n : observations) {
            if (!(n instanceof ObjectNode obs)) {
                continue;
            }
            if (CALIBRATION_OBSERVATION.equals(obs.path(TYPE).asText())) {
                toJiveIntents(obs);
            }
            else {
                // TargetObservation is not used in the jive model - all EVN
                // science observations are VlbiObservation. Its VLBI-specific
                // lists have no upstream equivalent; initialize them empty so
                // they deserialize as empty lists rather than staying null.
                obs.put(TYPE, VLBI_OBSERVATION);
                for (String list : List.of("phaseReference", "checkSource", "multiPhaseCenter")) {
                    if (!obs.has(list)) {
                        obs.set(list, mapper.createArrayNode());
                    }
                }
            }
            JsonNode target = obs.get("target");
            if (target instanceof ArrayNode targets && targets.size() > 1) {
                logger.warnf("import-std: splitting observation into %d observations, one per target",
                        targets.size());
                boolean first = true;
                for (JsonNode t : targets) {
                    ObjectNode clone = obs.deepCopy();
                    clone.set("target", t);
                    if (first) {
                        first = false;
                    } else {
                        // duplicated _ids break the reference resolution
                        clone.remove("_id");
                    }
                    expanded.add(clone);
                }
            } else {
                if (target instanceof ArrayNode targets) {
                    obs.set("target", targets.isEmpty() ? mapper.nullNode() : targets.get(0));
                }
                expanded.add(obs);
            }
        }
        observations.removeAll();
        expanded.forEach(observations::add);
    }

    /**
     * upstream CalibrationObservation.intent (single) -> jive intents (list).
     * Literals that do not exist in the jive enumeration are dropped.
     */
    private void toJiveIntents(ObjectNode obs) {
        JsonNode intent = obs.remove("intent");
        if (intent == null) {
            return;
        }
        String literal = intent.asText();
        if (JIVE_CALIBRATION_INTENTS.contains(literal)) {
            obs.withArray("intents").add(literal);
        } else {
            logger.warnf("import-std: dropping calibration intent '%s',"
                    + " it does not exist in the jive model", literal);
        }
    }

    /**
     * upstream TechnicalGoal.spectrum (ScienceSpectralWindow[]) ->
     * jive spectralLine (EVNSpectralLine[]).
     */
    private void transformTechnicalGoalsToJive(ArrayNode technicalGoals) {
        for (JsonNode tg : technicalGoals) {
            if (!(tg instanceof ObjectNode goal)) {
                continue;
            }
            JsonNode desiredSensitivity = goal.path("performance").path("desiredSensitivity");
            if (goal.get("spectrum") instanceof ArrayNode spectrum) {
                ArrayNode spectralLines = mapper.createArrayNode();
                for (JsonNode window : spectrum) {
                    toEvnSpectralLines((ObjectNode) window, desiredSensitivity, spectralLines);
                }
                goal.remove("spectrum");
                goal.set("spectralLine", spectralLines);
            }
        }
    }

    /**
     * One ScienceSpectralWindow -> one EVNSpectralLine per expectedSpectralLine
     * (a single line is synthesized when the window lists none).
     *   restFrequency      = expectedSpectralLine.restFrequency
     *   shift              = 0 (no upstream equivalent)
     *   range              = spectralWindowSetup.end - spectralWindowSetup.start
     *   resolution         = spectralWindowSetup.spectralResolution
     *   channelSensitivity = enclosing goal's performance.desiredSensitivity
     */
    private void toEvnSpectralLines(ObjectNode window, JsonNode desiredSensitivity,
                                    ArrayNode spectralLines) {
        ObjectNode setup = window.get("spectralWindowSetup") instanceof ObjectNode s
                ? s : mapper.createObjectNode();
        JsonNode range = quantityDifference(setup.get("end"), setup.get("start"));
        JsonNode resolution = setup.get("spectralResolution");
        JsonNode sensitivity = desiredSensitivity.isMissingNode() || desiredSensitivity.isNull()
                ? quantity(0.0, "milliJansky") : desiredSensitivity;

        JsonNode lines = window.get("expectedSpectralLine");
        ArrayNode expected;
        if (lines instanceof ArrayNode arr && !arr.isEmpty()) {
            expected = arr;
        } else {
            // no expected lines - synthesize one centred on the window
            expected = mapper.createArrayNode()
                    .add(mapper.createObjectNode().set("restFrequency",
                            quantityMean(setup.get("start"), setup.get("end"))));
        }
        for (JsonNode e : expected) {
            JsonNode rest = e.get("restFrequency");
            if (rest == null || rest.isNull()) {
                logger.warn("import-std: skipping spectral window, expectedSpectralLine has no restFrequency");
                continue;
            }
            ObjectNode line = mapper.createObjectNode();
            line.set("restFrequency", rest);
            line.set("shift", quantity(0.0, rest.path("unit").path("value").asText(null)));
            line.set("range", range);
            line.set("resolution", resolution == null ? range : resolution);
            line.set("channelSensitivity", sensitivity);
            spectralLines.add(line);
        }
    }

    /**
     * a - b as a RealQuantity node. When the units differ the values are
     * converted to the smaller of the two units, which also becomes the result
     * unit. Falls back to a zero-width quantity in b's unit when the units are
     * incompatible or the values are missing.
     */
    private JsonNode quantityDifference(JsonNode a, JsonNode b) {
        String unit = a != null && b != null ? commonUnit(a, b) : null;
        if (unit != null) {
            return quantity(valueIn(a, unit) - valueIn(b, unit), unit);
        }
        logger.warn("import-std: quantities have incompatible or missing units, using zero-width difference");
        return quantity(0.0, a != null ? a.path("unit").path("value").asText(null) : null);
    }

    /**
     * (a + b) / 2 as a RealQuantity node. When the units differ the values are
     * converted to the smaller of the two units, which also becomes the result
     * unit. Falls back to a zero quantity when the units are incompatible.
     */
    private JsonNode quantityMean(JsonNode a, JsonNode b) {
        String unit = a != null && b != null ? commonUnit(a, b) : null;
        if (unit != null) {
            return quantity((valueIn(a, unit) + valueIn(b, unit)) / 2, unit);
        }
        return quantity(0.0, null);
    }

    /**
     * The unit in which two RealQuantity nodes can be combined: their shared
     * unit when equal, otherwise the smaller of the two when they are known,
     * same-dimension units. Null when the units are incompatible or missing.
     */
    private String commonUnit(JsonNode a, JsonNode b) {
        String ua = a.path("unit").path("value").asText();
        String ub = b.path("unit").path("value").asText();
        if (ua.equals(ub)) {
            return ua;
        }
        UnitScale sa = UNIT_SCALES.get(ua);
        UnitScale sb = UNIT_SCALES.get(ub);
        if (sa != null && sb != null && sa.dim().equals(sb.dim())) {
            return sa.factor() <= sb.factor() ? ua : ub;
        }
        return null;
    }

    /**
     * The value of a RealQuantity node converted to the given unit. The caller
     * must have obtained `unit` via {@link #commonUnit}, which guarantees the
     * conversion is possible.
     */
    private double valueIn(JsonNode q, String unit) {
        String src = q.path("unit").path("value").asText();
        if (src.equals(unit)) {
            return q.path("value").asDouble();
        }
        UnitScale s = UNIT_SCALES.get(src);
        UnitScale t = UNIT_SCALES.get(unit);
        return q.path("value").asDouble() * s.factor() / t.factor();
    }

    private ObjectNode quantity(double value, String unit) {
        ObjectNode q = mapper.createObjectNode();
        q.put(TYPE, "ivoa:RealQuantity");
        if (unit != null) {
            q.putObject("unit").put("value", unit);
        }
        q.put("value", value);
        return q;
    }

    /**
     * Fill in members that are required in the jive model but absent upstream.
     */
    private void injectJiveDefaults(ObjectNode proposal) {
        if (!proposal.has("aiAcknowledged")) {
            proposal.put("aiAcknowledged", true);
        }
        boolean firstPiSeen = false;
        for (JsonNode inv : proposal.withArray("investigators")) {
            if (!(inv instanceof ObjectNode i)) {
                continue;
            }
            if (!i.has("isContactAuthor")) {
                boolean isPi = "PI".equals(i.path("type").asText());
                i.put("isContactAuthor", isPi && !firstPiSeen);
                firstPiSeen |= isPi;
            } else {
                firstPiSeen |= "PI".equals(i.path("type").asText())
                        && i.path("isContactAuthor").asBoolean();
            }
            if (i.get("person") instanceof ObjectNode person && !person.has("deleted")) {
                person.put("deleted", false);
            }
        }
        // any other Person objects embedded elsewhere in the tree
        addPersonDefaults(proposal);
    }

    /** Recursively set deleted=false on proposal:Person nodes lacking it. */
    private void addPersonDefaults(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            if (PERSON.equals(obj.path(TYPE).asText()) && !obj.has("deleted")) {
                obj.put("deleted", false);
            }
            obj.forEach(this::addPersonDefaults);
        } else if (node instanceof ArrayNode arr) {
            arr.forEach(this::addPersonDefaults);
        }
    }
}
