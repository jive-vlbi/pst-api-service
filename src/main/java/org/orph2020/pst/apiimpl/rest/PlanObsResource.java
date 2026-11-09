package org.orph2020.pst.apiimpl.rest;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.ivoa.dm.ivoa.RealQuantity;
import org.ivoa.dm.proposal.prop.*;
import org.jboss.logging.Logger;
import org.orph2020.pst.apiimpl.CurrentUserChecks;
import org.orph2020.pst.common.json.PlanObsCheck;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Check the stored PlanObs (EVN Observation Planner) configuration of each observation
 * against its technical goal. The PlanObs configuration string is handed to the
 * 'planobs_check.py' script, which replays it through vlbiplanobs and returns the
 * computed values as JSON; those values are then compared to the technical goal here.
 * The result is informational only - it does not gate proposal submission.
 */
@Path("proposals/{proposalCode}/planobs")
@Tag(name = "proposals-planobs")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("default-roles-orppst")
public class PlanObsResource extends ObjectResourceBase {
    private static final Logger logger = Logger.getLogger(PlanObsResource.class);

    @Inject
    CurrentUserChecks currentUserChecks;

    @ConfigProperty(name = "planobs.python-path")
    String planObsPythonPath;

    //when unset, the planobs_check.py bundled as a classpath resource
    //(added to the native image via quarkus.native.resources.includes) is used
    @ConfigProperty(name = "planobs.script-path")
    Optional<String> planObsScriptPath;

    //when unset, the bundled planobs_pdf.py is used; it is extracted next to
    //planobs_check.py because it imports that script's parsing helpers
    @ConfigProperty(name = "planobs.pdf-script-path")
    Optional<String> planObsPdfScriptPath;

    @ConfigProperty(name = "planobs.timeout-seconds", defaultValue = "120")
    long planObsTimeoutSeconds;

    // conversion factors to canonical units, keyed by the unit strings the GUI
    // writes into RealQuantity.unit (see webui physicalUnits/PhysicalUnits.tsx)
    private static final Map<String, Double> TO_JY = Map.of(
            "Jansky", 1.0, "milliJansky", 1e-3, "microJansky", 1e-6);
    private static final Map<String, Double> TO_MAS = Map.of(
            "microarcsec", 1e-3, "milliarcsec", 1.0, "arcsec", 1e3,
            "arcmin", 6e4, "milliradians", 206264.806, "degrees", 3.6e6);
    private static final Map<String, Double> TO_ARCSEC = Map.of(
            "microarcsec", 1e-6, "milliarcsec", 1e-3, "arcsec", 1.0,
            "arcmin", 60.0, "milliradians", 206.264806, "degrees", 3600.0);
    private static final Map<String, Double> TO_GHZ = Map.of(
            "Hz", 1e-9, "kHz", 1e-6, "MHz", 1e-3, "GHz", 1.0, "THz", 1e3);

    // the observing bands the technical goal GUI lets users pick
    // (webui technicalGoals/observingBand.ts), mapped to PlanObs band names
    private static final String[] GOAL_BAND_NAMES = {
            "92cm", "49cm", "30cm", "21cm", "18cm", "13cm", "6cm", "5cm",
            "3.6cm", "2.5cm", "2cm", "1.3cm", "0.7cm"};
    private static final double[] GOAL_BAND_GHZ = {
            0.33, 0.6, 1, 1.4, 1.7, 2.3, 5, 6, 8.3, 12, 15, 23, 43};

    private static final double BAND_MATCH_TOLERANCE = 0.05;

    private static final Set<String> AVAILABLE_STATIONS = Set.of(
            "Jb1", "Jb2", "Wb", "Ef", "Mc", "Nt", "O8", "O6", "Sh", "T6", "Ur", "Tr", "Mh", "Ys", "Hh", "Wz", "Ro70", "Ro34", "Sm", "Ka", "Ny", "Me", "Cm", "Da", "De", "Kn", "Pi", "Br", "Fd", "Hn", "Kp", "La", "Mk", "Nl", "Ov", "Pt", "Sc", "Gb", "Y27", "Ir", "Kt", "Ky", "Ku", "Kc", "Sr", "Km", "Gt"
    );

    @GET
    @Path("check")
    @Operation(summary = "check each observation's PlanObs configuration against its " +
            "technical goal, returning per-observation info/warnings/errors")
    public PlanObsCheck checkPlanObs(@PathParam("proposalCode") Long proposalCode)
            throws WebApplicationException {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = findObject(ObservingProposal.class, proposalCode);

        List<PlanObsCheck.ObservationCheck> checks = new ArrayList<>();
        Set<String> externalStations = new TreeSet<>();
        for (Observation observation : proposal.getObservations()) {
            checks.add(checkObservation(observation, externalStations));
        }
        PlanObsCheck result = new PlanObsCheck(proposalCode, checks);
        if (!externalStations.isEmpty()) {
            result.warnings = List.of(
                    "The following stations need an external proposal to be requested: "
                            + String.join(", ", externalStations) + ".");
        }
        return result;
    }

    private PlanObsCheck.ObservationCheck checkObservation(Observation observation,
                                                         Set<String> externalStations)
            throws WebApplicationException {
        PlanObsCheck.ObservationCheck check = new PlanObsCheck.ObservationCheck();
        check.observationId = observation.getId();

        Target target = observation.getTarget();
        if (target == null || target.getSourceName() == null) {
            throw new WebApplicationException(
                    "Observation " + observation.getId() + " has no target", 500);
        }
        check.targetName = target.getSourceName();

        TechnicalGoal goal = observation.getTechnicalGoal();
        if (goal == null) {
            throw new WebApplicationException(
                    "Observation '" + check.targetName
                            + "' has no technical goal to check against", 500);
        }
        check.technicalGoalId = goal.getId();
        if (goal.getPerformance() == null) {
            throw new WebApplicationException("Technical goal has no performance parameters", 500);
        }

        String planObsConfig = observation.getRequestedResources() != null
                ? observation.getRequestedResources().getPlanObsConfig() : null;
        if (planObsConfig == null || planObsConfig.isBlank()) {
            throw new WebApplicationException(
                    "Observation '" + check.targetName
                            + "' has no PlanObs configuration", 500);
        }

        
        List<String> info = new ArrayList<>();
        List<String> warn = new ArrayList<>();
        List<String> error = new ArrayList<>();

        JsonNode planObs;
        try {
            planObs = runPlanObsScript(planObsConfig);
            check.checked = true;
        } catch (Exception e) {
            logger.error("PlanObs check failed for observation "
                    + observation.getId(), e);
            throw new WebApplicationException(
                    "Could not evaluate the PlanObs configuration of '"
                            + check.targetName + "'", 500);
        }
        check.values = mapper.convertValue(planObs, Map.class);

        //the script reports an unparseable/invalid configuration as a top-level error
        if (planObs.path("error").isTextual()) {
            throw new WebApplicationException(
                    "PlanObs could not evaluate the configuration of '"
                            + check.targetName + "': "
                            + planObs.path("error").asText(), 400);
        }
        for (JsonNode warning : planObs.path("warnings")) {
            warn.add(warning.asText());
        }

        //selected stations the script had to exclude, grouped by reason
        //(e.g. 'band not available', 'not real-time capable', 'unknown station')
        Map<String, SortedSet<String>> excludedByReason = new TreeMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it =
                planObs.path("excludedStations").fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> excluded = it.next();
            excludedByReason.computeIfAbsent(
                            excluded.getValue().asText(), r -> new TreeSet<>())
                    .add(excluded.getKey());
        }
        excludedByReason.forEach((reason, stations) -> warn.add(
                "Stations excluded from the PlanObs computation (" + reason
                        + "): " + String.join(", ", stations) + "."));

        for (JsonNode station : planObs.path("stations")) {
            if (!AVAILABLE_STATIONS.contains(station.asText())) {
                externalStations.add(station.asText());
            }
        }

        checkBand(goal, planObs, error);

        if (observation.getTarget() == null || observation.getTarget().getSourceName() == null) {
            throw new WebApplicationException("Observation has no target (name)", 500);
        }
        String targetName = observation.getTarget().getSourceName();
        boolean foundTarget = false;
        JsonNode targets = planObs.path("targets");
        for (Iterator<Map.Entry<String, JsonNode>> it = targets.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> targetEntry = it.next();
            JsonNode entry = targetEntry.getValue();
            if (extractTargetName(targetEntry.getKey()).equals(targetName)) {
                foundTarget = true;
            }
            else {
                continue;
            }
            if (!entry.path("ok").asBoolean()) {
                error.add("PlanObs could not compute '" + targetEntry.getKey() + "': "
                        + entry.path("error").asText());
                continue;
            }
            compareGoalToTarget(goal, targetName, planObs, entry, info, warn);
        }

        if (!foundTarget) {
            error.add("Target '" + targetName + "' not found in PlanObs configuration");
        }

        check.info = info;
        check.warnings = warn;
        check.errors = error;
        return check;
    }

    // ------------------------------------------------------------------
    // technical goal comparisons
    // ------------------------------------------------------------------

    /** Check the PlanObs observing band against the goal's representative spectral point. */
    static void checkBand(TechnicalGoal goal, JsonNode planObs, List<String> error) {
        PerformanceParameters perf = goal.getPerformance();
        Double goalGHz = toGigahertz(perf.getRepresentativeSpectralPoint());
        if (goalGHz == null) {
            throw new WebApplicationException("Technical goal has no representative spectral point", 500);
        }
        String goalBand = closestGoalBand(goalGHz);
        if (goalBand == null) {
            throw new WebApplicationException("Technical goal's representative spectral point does not map to any known band", 400);
        }
        String planObsBand = planObs.path("band").asText(null);
        if (planObsBand == null) {
            throw new WebApplicationException("PlanObs configuration has no band", 400);
        }
        double planObsGHz = planObs.path("frequencyGHz").asDouble();
        if (!goalBand.equalsIgnoreCase(planObsBand)) {
            error.add("PlanObs configuration is for band '" + planObsBand
                    + "' (" + fmt(planObsGHz)
                    + " GHz) but the technical goal is for band '" + goalBand
                    + "' (" + fmt(goalGHz) + " GHz).");
        }
    }

    /** Compare the PlanObs values of one target entry against the technical goal. */
    static void compareGoalToTarget(TechnicalGoal goal, String targetName, JsonNode planObs, JsonNode entry,
                                    List<String> info, List<String> warn) {
        PerformanceParameters perf = goal.getPerformance();
        String label = extractTargetName(entry.path("spec").asText("?"));
        Double desiredJy = toJansky(perf.getDesiredSensitivity());
        Double desiredResMas = toMilliarcsec(perf.getDesiredAngularResolution());
        Double desiredScaleMas = toMilliarcsec(perf.getDesiredLargestScale());
        if (!planObs.hasNonNull("totalChannels")) {
            throw new WebApplicationException("PlanObs configuration has no totalChannels", 400);
        }
        double totalChannels = planObs.path("totalChannels").asDouble();

        List<EVNSpectralLine> spectralLines = goal.getSpectralLine();
        List<Double> channelSensitivityJy = new ArrayList<>();
        if (spectralLines != null) {
            for (int i = 0; i < spectralLines.size(); i++) {
                EVNSpectralLine line = spectralLines.get(i);
                RealQuantity sensitivity = line.getChannelSensitivity();
                if (sensitivity == null) {
                    throw new WebApplicationException("Technical goal has no channel sensitivity for spectral line " + i, 500);
                }
                channelSensitivityJy.add(toJansky(sensitivity));
            }
        }

        for (JsonNode srcNode : entry.path("sources")) {
            String src = srcNode.asText();
            String srcLabel = "'" + src + "'"
                    + (src.equals(label) ? "" : " (" + label + ")");

            Double rms = thermalNoiseJy(entry, src);
            if (rms > desiredJy) {
                warn.add("PlanObs thermal noise for " + srcLabel + " ("
                        + fmtJy(rms) + ") is above the desired sensitivity ("
                        + fmtJy(desiredJy) + ").");
            }

            JsonNode beam = entry.path("beamMas").path(src);
            if (!beam.hasNonNull("bmaj")) {
                throw new WebApplicationException("PlanObs has no synthesized beam for " + srcLabel + ".", 400);
            }
            if (beam.path("bmaj").asDouble() > desiredResMas) {
                warn.add("PlanObs synthesized beam for " + srcLabel + " ("
                        + fmt(beam.path("bmaj").asDouble())
                        + " mas) is larger than the desired angular resolution ("
                        + fmt(desiredResMas) + " mas).");
            }

            JsonNode baseline = entry.path("baselinesKm").path(src);
            if (!baseline.hasNonNull("largestScaleMas")) {
                throw new WebApplicationException("PlanObs has no largest recoverable scale for " + srcLabel + ".", 400);
            }
            if (baseline.path("largestScaleMas").asDouble() < desiredScaleMas) {
                warn.add("PlanObs largest recoverable scale for " + srcLabel
                        + " (" + fmt(baseline.path("largestScaleMas").asDouble())
                        + " mas) is smaller than the desired largest scale ("
                        + fmt(desiredScaleMas) + " mas).");
            }

            // channel sensitivity: estimated per-channel rms scales with sqrt(#channels)
            double channelRms = rms * Math.sqrt(totalChannels);
            for (int i = 0; i < channelSensitivityJy.size(); i++) {
                Double chanJy = channelSensitivityJy.get(i);
                if (channelRms > chanJy) {
                    warn.add("Estimated PlanObs noise per spectral channel for "
                            + srcLabel + " (" + fmtJy(channelRms)
                            + ") is above the channel sensitivity of spectral line "
                            + (i + 1) + " (" + fmtJy(chanJy) + ").");
                }
            }
        }

        CorrelatorParameters corr = goal.getCorrelatorParameters();
        Double fovArcsec = corr != null ? toArcsec(corr.getFieldOfView()) : null;
        if (fovArcsec != null) {
            Double timeSmearing = jsonDouble(entry, "timeSmearingArcsec");
            Double bandwidthSmearing = jsonDouble(entry, "bandwidthSmearingArcsec");
            Double smearingLimit = minIgnoreNull(timeSmearing, bandwidthSmearing);
            if (smearingLimit != null && fovArcsec > smearingLimit) {
                warn.add("The desired field of view (" + fmt(fovArcsec)
                        + " arcsec) exceeds the PlanObs smearing limit (~"
                        + fmt(smearingLimit) + " arcsec).");
            }
        }

        Double sunSep = jsonDouble(entry, "sunConstraintDeg");
        if (sunSep != null) {
            info.add("PlanObs reports the target gets within "
                    + fmt(sunSep)
                    + " deg of the Sun during the year.");
        }
    }

    /** Add error when observation targets are missing from the PlanObs configuration. */
    static void checkTargetCoverage(Observation observation, List<String> targetNames,
                                    List<String> error) {
        if (observation.getTarget() == null || observation.getTarget().getSourceName() == null) {
            throw new WebApplicationException("Observation has no target (name)", 500);
        }
        String targetName = observation.getTarget().getSourceName();
        if (!targetNames.contains(targetName)) {
            error.add("'" + targetName + "' is not in the PlanObs configuration targets.");
        }
    }

    // ------------------------------------------------------------------
    // PlanObs script invocation
    // ------------------------------------------------------------------

    private volatile String bundledScriptPath;

    private String resolveScriptPath() throws IOException {
        if (planObsScriptPath.isPresent()) {
            return planObsScriptPath.get();
        }
        if (bundledScriptPath == null) {
            synchronized (this) {
                if (bundledScriptPath == null) {
                    java.nio.file.Path temp =
                            java.nio.file.Files.createTempFile("planobs_check", ".py");
                    try (java.io.InputStream in = PlanObsResource.class
                            .getResourceAsStream("/planobs_check.py")) {
                        Objects.requireNonNull(in,
                                "bundled /planobs_check.py resource is missing");
                        java.nio.file.Files.copy(in, temp,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    temp.toFile().deleteOnExit();
                    bundledScriptPath = temp.toString();
                }
            }
        }
        return bundledScriptPath;
    }

    private volatile String bundledPdfScriptPath;

    private String resolvePdfScriptPath() throws IOException {
        if (planObsPdfScriptPath.isPresent()) {
            return planObsPdfScriptPath.get();
        }
        if (bundledPdfScriptPath == null) {
            synchronized (this) {
                if (bundledPdfScriptPath == null) {
                    //planobs_pdf.py imports planobs_check.py, so both are extracted
                    //into the same directory (the script dir is on sys.path)
                    java.nio.file.Path tempDir =
                            java.nio.file.Files.createTempDirectory("planobs_scripts");
                    tempDir.toFile().deleteOnExit();
                    for (String scriptName : new String[]{"planobs_check.py", "planobs_pdf.py"}) {
                        java.nio.file.Path script = tempDir.resolve(scriptName);
                        try (java.io.InputStream in = PlanObsResource.class
                                .getResourceAsStream("/" + scriptName)) {
                            Objects.requireNonNull(in,
                                    "bundled /" + scriptName + " resource is missing");
                            java.nio.file.Files.copy(in, script,
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                        script.toFile().deleteOnExit();
                    }
                    bundledPdfScriptPath = tempDir.resolve("planobs_pdf.py").toString();
                }
            }
        }
        return bundledPdfScriptPath;
    }

    /**
     * Run 'planobs_pdf.py' over the given stored planObsConfig strings. The script writes
     * 'planobs_<i>.pdf' into outputDir per config (i = position in the list) and reports
     * per-config errors inside its JSON output.
     * @param configs stored planObsConfig strings, one per observation to report on
     * @param outputDir directory the pdf files are written to (the latex working directory)
     * @return the script's JSON output: {"files":[{"index":i,"file":...}],"errors":[...]}
     */
    JsonNode runPlanObsPdfScript(List<String> configs, String outputDir)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(
                List.of(planObsPythonPath, resolvePdfScriptPath(), outputDir));
        command.addAll(configs);
        Process process = new ProcessBuilder(command).start();

        // drain both streams concurrently or a full stderr/stdout buffer can block the child
        CompletableFuture<byte[]> stdout = CompletableFuture.supplyAsync(
                () -> readFully(process.getInputStream()));
        CompletableFuture<byte[]> stderr = CompletableFuture.supplyAsync(
                () -> readFully(process.getErrorStream()));

        if (!process.waitFor(planObsTimeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("PlanObs pdf generation timed out after "
                    + planObsTimeoutSeconds + " seconds");
        }
        String out = new String(stdout.join(), StandardCharsets.UTF_8);
        String err = new String(stderr.join(), StandardCharsets.UTF_8);
        if (process.exitValue() != 0 || out.isBlank()) {
            logger.warnf("PlanObs pdf script failed (exit %d): %s", process.exitValue(), err);
            throw new IOException("PlanObs pdf script failed"
                    + (err.isBlank() ? "" : ": " + abbreviate(err)));
        }
        return mapper.readTree(out);
    }

    private JsonNode runPlanObsScript(String planObsConfig)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(planObsPythonPath, resolveScriptPath(), planObsConfig)
                .start();

        // drain both streams concurrently or a full stderr/stdout buffer can block the child
        CompletableFuture<byte[]> stdout = CompletableFuture.supplyAsync(
                () -> readFully(process.getInputStream()));
        CompletableFuture<byte[]> stderr = CompletableFuture.supplyAsync(
                () -> readFully(process.getErrorStream()));

        if (!process.waitFor(planObsTimeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("PlanObs check timed out after "
                    + planObsTimeoutSeconds + " seconds");
        }
        String out = new String(stdout.join(), StandardCharsets.UTF_8);
        String err = new String(stderr.join(), StandardCharsets.UTF_8);
        if (process.exitValue() != 0 || out.isBlank()) {
            logger.warnf("PlanObs script failed (exit %d): %s", process.exitValue(), err);
            throw new IOException("PlanObs script failed"
                    + (err.isBlank() ? "" : ": " + abbreviate(err)));
        }
        return mapper.readTree(out);
    }

    private static byte[] readFully(java.io.InputStream stream) {
        try {
            return stream.readAllBytes();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private static String abbreviate(String text) {
        return text.length() <= 300 ? text : "..." + text.substring(text.length() - 300);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** The part of a store-target spec before '/': the source name (or coordinates). */
    private static String extractTargetName(String spec) {
        int slash = spec.indexOf('/');
        return slash >= 0 ? spec.substring(0, slash).trim() : spec.trim();
    }

    private static Double convert(RealQuantity quantity, Map<String, Double> toCanonical) {
        if (quantity == null || quantity.getValue() == null || quantity.getUnit() == null) {
            throw new WebApplicationException("Quantity has no value or unit", 400);
        }
        Double factor = toCanonical.get(quantity.getUnit().value());
        if (factor == null) {
            throw new WebApplicationException("Unknown unit: " + quantity.getUnit().value(), 400);
        }
        return quantity.getValue() * factor;
    }

    private static Double toJansky(RealQuantity quantity) {
        return convert(quantity, TO_JY);
    }

    private static Double toMilliarcsec(RealQuantity quantity) {
        return convert(quantity, TO_MAS);
    }

    private static Double toArcsec(RealQuantity quantity) {
        return convert(quantity, TO_ARCSEC);
    }

    private static Double toGigahertz(RealQuantity quantity) {
        return convert(quantity, TO_GHZ);
    }

    private static Double thermalNoiseJy(JsonNode entry, String source) {
        JsonNode noise = entry.path("thermalNoiseJy");
        if (noise.isNumber()) {
            return noise.asDouble();
        }
        JsonNode perSource = noise.path(source);
        if (!perSource.isNumber()) {
            throw new WebApplicationException("PlanObs configuration has no thermal noise for source '" + source + "'", 400);
        }
        return perSource.asDouble();
    }

    private static Double jsonDouble(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.path(field).asDouble() : null;
    }

    private static Double minIgnoreNull(Double a, Double b) {
        if (a == null) {
            return b;
        }
        return b == null ? a : Math.min(a, b);
    }

    /** The GUI observing band whose frequency is closest to the given frequency. */
    private static String closestGoalBand(double gigahertz) {
        int closest = 0;
        for (int i = 1; i < GOAL_BAND_GHZ.length; i++) {
            if (Math.abs(GOAL_BAND_GHZ[i] - gigahertz)
                    < Math.abs(GOAL_BAND_GHZ[closest] - gigahertz)) {
                closest = i;
            }
        }
        // only accept the closest band if it actually is close - the spectral point
        // could in principle be a custom frequency between bands
        return Math.abs(GOAL_BAND_GHZ[closest] - gigahertz) / gigahertz
                <= BAND_MATCH_TOLERANCE ? GOAL_BAND_NAMES[closest] : null;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.4g", value);
    }

    private static String fmtJy(double jansky) {
        if (jansky < 1e-3) {
            return fmt(jansky * 1e6) + " uJy";
        }
        return jansky < 1 ? fmt(jansky * 1e3) + " mJy" : fmt(jansky) + " Jy";
    }
}
