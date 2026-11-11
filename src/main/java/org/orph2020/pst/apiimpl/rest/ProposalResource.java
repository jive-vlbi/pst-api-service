package org.orph2020.pst.apiimpl.rest;
/*
 * Created on 16/03/2022 by Paul Harrison (paul.harrison@manchester.ac.uk).
 */

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.TypedQuery;
import org.apache.commons.io.FileUtils;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.ivoa.dm.ivoa.RealQuantity;
import org.ivoa.dm.proposal.management.ProposalManagementModel;
import org.ivoa.dm.proposal.management.SubmittedProposal;
import org.ivoa.dm.proposal.prop.*;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.ResponseStatus;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestQuery;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import org.orph2020.pst.common.json.ObjectIdentifier;
import org.orph2020.pst.common.json.ProposalCycleSynopsis;
import org.orph2020.pst.common.json.ProposalSynopsis;
import org.orph2020.pst.common.json.SubmissionInfo;
import org.orph2020.pst.common.json.SubmittedProposalSynopsis;
import org.orph2020.pst.apiimpl.CurrentUserChecks;

import jakarta.annotation.security.RolesAllowed;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.orph2020.pst.common.json.ProposalValidation;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/*
   For use cases see:
         https://gitlab.com/opticon-radionet-pilot/proposal-submission-tool/requirements/-/blob/main/UseCases.adoc
 */
//TODO - should really ensure that submitted proposals are not editable even via the direct {proposalCode} route

//TODO - split more parameters of ObservingProposals out of this source file into their own files and provide more specific tags
@Path("proposals")
@Tag(name = "proposals")
@Produces(MediaType.APPLICATION_JSON)
@ApplicationScoped
//@RolesAllowed("default-roles-orppst")
public class ProposalResource extends ObjectResourceBase {
    private final Logger logger;
    @Inject
    ProposalDocumentStore proposalDocumentStore;

    @Inject
    StandardProposalMapper standardProposalMapper;

    public ProposalResource(Logger logger) {
        this.logger = logger;
    }

    @Inject
    ObservationResource observationResource;
    @Inject
    TechnicalGoalResource technicalGoalResource;
    @Inject
    ProposalCyclesResource proposalCyclesResource;
    @Inject
    SubjectMapResource subjectMapResource;
    @Inject
    JsonWebToken userInfo;
//    UserInfo userInfo; // IMPL it would be nice to use UserInfo
    @Inject
    JustificationsResource justificationsResource;
    @Inject
    PlanObsResource planObsResource;
    @Inject
    CurrentUserChecks currentUserChecks;

    private static final String proposalRoot = "{proposalCode}";

    private static final String targetsRoot = proposalRoot + "/targets";
    private static final String fieldsRoot = proposalRoot + "/fields";

    // needed for import
    @Inject
    PersonResource personResource;

    @Inject
    OrganizationResource organizationResource;

    //needed for import.
    @Inject
    SupportingDocumentResource supportingDocumentResource;

    //needed for standard import investigator notifications
    @Inject
    InvestigatorResource investigatorResource;


    private List<ProposalSynopsis> getSynopses(String queryStr) {
        List<ProposalSynopsis> result = new ArrayList<>();
        Query query = em.createQuery(queryStr);
        List<Object[]> results = query.getResultList();
        for (Object[] r : results) {
            result.add(
                    new ProposalSynopsis((long) r[0], (String) r[1], (String) r[2], (ProposalKind) r[3])
            );
        }
        populateSubmissions(result);
        return result;
    }

    private String reviewStatus(SubmittedProposal prop) {
        String status = "Awaiting";
        if(!prop.getReviews().isEmpty())
            status = "In review";
        if(prop.getSuccessful())
            status = "Success";
        return status;
    }

    private void populateSubmissions(List<ProposalSynopsis> synopses) {
        if (synopses.isEmpty()) {
            return;
        }
        List<Long> ids = synopses.stream().map(synopsis -> synopsis.code).toList();
        Query query = em.createQuery(
                "select r.proposal._id, c._id, c.title, s "
                        + "from ProposalCycle c "
                        + "join c.submittedProposals s "
                        + "join s.relatedProposals r "
                        + "where r.proposal._id in :ids");
        query.setParameter("ids", ids);
        Map<Long, ProposalSynopsis> byId = new HashMap<>();
        for (ProposalSynopsis synopsis : synopses) {
            byId.put(synopsis.code, synopsis);
        }
        List<Object[]> rows = query.getResultList();
        for (Object[] row : rows) {
            ProposalSynopsis synopsis = byId.get((Long) row[0]);
            if (synopsis != null) {
                SubmittedProposal submitted = (SubmittedProposal) row[3];
                synopsis.submissions.add(new SubmissionInfo(
                        submitted.getId(), (long) row[1], (String) row[2],
                        submitted.getSubmissionDate(), reviewStatus(submitted)));
            }
        }
    }

    private ProposalSynopsis createSynopsisFromProposal(ObservingProposal proposal) {
        return new ProposalSynopsis(proposal.getId(), proposal.getTitle(), proposal.getSummary(),
                proposal.getKind());
    }

    private String modifyProposalTitle(String currentTitle, String modifier) {
        int titleLength = currentTitle.length();
        int maxTitleLength = 255; //have we got the max length codified somewhere?

        if (titleLength > maxTitleLength - modifier.length()) {
            return currentTitle.substring(0, titleLength - modifier.length()) + modifier;
        } else {
            return currentTitle + modifier;
        }
    }

    @GET
    @Operation(summary = "get the synopsis for each Proposal in the database, optionally provide an investigator name and/or a proposal title to see specific proposals.  Filters out submitted copies.")
    @RolesAllowed("default-roles-orppst")
    public List<ProposalSynopsis> getProposals(@RestQuery String investigatorName, @RestQuery String title) {

        boolean noQuery = investigatorName == null && title == null;
        boolean investigatorOnly = investigatorName != null && title == null;
        boolean titleOnly = investigatorName == null && title != null;
        Long personId = subjectMapResource.subjectMap(userInfo.getSubject()).getPerson().getId();

        //if 'ProposalSynopsis' is modified we should check these Strings for suitability
        //Investigator table is joined twice, once for user view scope and again for searching other investigators.
        String baseStr = "select distinct o._id,o.title,o.summary,o.kind from ObservingProposal o, Investigator inv, Investigator i "
                        + "where inv member of o.investigators and inv.person._id = " + personId + " and i member of o.investigators ";
        String orderByStr = "order by o.title";
        String investigatorLikeStr = "and i.person.fullName like '" +investigatorName+ "' ";
        String titleLikeStr = "o.title like '" +title+ "' ";

        if (noQuery) {
            return getSynopses(baseStr  + orderByStr);
        } else if (investigatorOnly) {
            return getSynopses(baseStr + investigatorLikeStr +  orderByStr);
        } else if (titleOnly) {
            return getSynopses(baseStr + "and " + titleLikeStr  + orderByStr);
        } else { //name and title given as queries
            return getSynopses(baseStr + investigatorLikeStr + "and " + titleLikeStr  + orderByStr);
        }
    }

    private ObservingProposal singleObservingProposal(Long proposalCode)
    {
        TypedQuery<ObservingProposal> q = em.createQuery(
                "Select o From ObservingProposal o, Investigator i where i member of o.investigators "
                        + "and o._id = :pid and i.person._id = :uid",
                ObservingProposal.class
        );
        q.setParameter("pid", proposalCode);
        q.setParameter("uid", subjectMapResource.subjectMap(userInfo.getSubject()).getPerson().getId());
        return q.getSingleResult();
    }

    @GET
    @Operation(summary = "get the Proposal specified by the 'proposalCode'")
    @APIResponse(
            responseCode = "200",
            description = "get a single Proposal specified by the code"
    )
    @Path(proposalRoot)
    @RolesAllowed("default-roles-orppst")
    public ObservingProposal getObservingProposal(@PathParam("proposalCode") Long proposalCode)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        return singleObservingProposal(proposalCode);
    }

    @GET
    @Operation(summary = "get the submission status(es) of the proposal specified by 'proposalCode' - the list of its active submissions to observing cycles; an empty list means the proposal is not submitted")
    @APIResponse(
            responseCode = "200",
            description = "the list of active submissions of the specified proposal"
    )
    @Path(proposalRoot + "/submissionStatus")
    @RolesAllowed("default-roles-orppst")
    public List<SubmittedProposalSynopsis> getProposalSubmissionStatus(@PathParam("proposalCode") Long proposalCode)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);

        Query query = em.createQuery(
                "select c._id, s from ProposalCycle c "
                        + "join c.submittedProposals s "
                        + "join s.relatedProposals r "
                        + "where r.proposal._id = :pid");
        query.setParameter("pid", proposalCode);
        List<Object[]> results = query.getResultList();

        List<SubmittedProposalSynopsis> submissionStatus = new ArrayList<>();
        for (Object[] r : results) {
            SubmittedProposal prop = (SubmittedProposal) r[1];
            submissionStatus.add(new SubmittedProposalSynopsis(
                    prop.getId(),
                    prop.getTitle(),
                    prop.getSummary(),
                    prop.getKind(),
                    proposalCode,
                    (long) r[0],
                    prop.getSubmissionDate(),
                    reviewStatus(prop)
            ));
        }
        return submissionStatus;
    }

    @POST
    @Operation(summary = "create a new Proposal in the database")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @ResponseStatus(value = 201)
    @RolesAllowed("default-roles-orppst")
    public ObservingProposal createObservingProposal(ObservingProposal op)
            throws WebApplicationException {
        if (!op.getAiAcknowledged()) {
            throw new WebApplicationException("Proper AI usage acknowledgment is required", 400);
        }
        ObservingProposal persisted = persistObject(op);

        //use the newly persisted proposal id (code) to create storage locations
        try {
            proposalDocumentStore.createStorePaths(persisted.getId());
        } catch (IOException e) {
            //if these directories cannot be created, then we should roll back
            throw new WebApplicationException(e);
        }

        return persisted;
    }

    @DELETE
    @Path(proposalRoot)
    @Operation(summary = "remove the ObservingProposal specified by the 'proposalCode'")
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response deleteObservingProposal(@PathParam("proposalCode") long code)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsPi(code);
        //clean up the document store for this proposal
        try {
            proposalDocumentStore.removeStorePath(String.valueOf(code));
        } catch (IOException e) {
            throw new WebApplicationException(e);
        }
        // IMPL need to delete observations first
        ObservingProposal prop = findObject(ObservingProposal.class, code);
        prop.getObservations().forEach(observation -> em.remove(observation));
        return removeObject(ObservingProposal.class, code);
    }

    @POST
    @Path(proposalRoot)
    @Operation(summary = "clone ObservingProposal specified by the 'proposalCode'")
    @Transactional(rollbackOn = {WebApplicationException.class})
    @ResponseStatus(value = 201)
    @RolesAllowed("default-roles-orppst")
    public ObservingProposal cloneObservingProposal(@PathParam("proposalCode") long code)
          throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(code);
        ObservingProposal prop = findObject(ObservingProposal.class, code);
        prop.forceLoad();
        ObservingProposal newProp;
        synchronized (MODEL_CONTEXT_LOCK) {
            new ProposalModel().createContext(); //IMPL nasty clone API...
            newProp = new ObservingProposal(prop);
            newProp.updateClonedReferences();
        }

        ObservingProposal clonedProp = persistObject(newProp);

        //copy the document store for the new, cloned proposal
        try {
            proposalDocumentStore.copyStore(
                    prop.getId().toString(),
                    clonedProp.getId().toString(),
                    clonedProp.getSupportingDocuments()
            );
        }
        catch (IOException e) {
            throw new WebApplicationException(e);
        }

        //add '(clone)' to the end of the title string
        clonedProp.setTitle(modifyProposalTitle(prop.getTitle(), " (clone)"));

        return clonedProp;
    }


    //********************** TITLE ***************************

    @GET
    @Path(proposalRoot + "/title")
    @Operation(summary = "get the title of the ObservingProposal specified by 'proposalCode'")
    @RolesAllowed("default-roles-orppst")
    public Response getObservingProposalTitle(@PathParam("proposalCode") Long proposalCode) {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = singleObservingProposal(proposalCode);
        return responseWrapper(proposal.getTitle(), 200);
    }

    //TODO - add more checks, consider where to put observatory / instrument specific validation.
    @GET
    @Path(proposalRoot + "/validate")
    @Operation(summary = "validate the proposal, get summary strings of it's state.  Optionally pass a cycle to compare dates with.")
    @RolesAllowed("default-roles-orppst")
    public ProposalValidation validateObservingProposal(@PathParam("proposalCode") Long proposalCode, @RestQuery long cycleId) {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = singleObservingProposal(proposalCode);
        boolean valid = true;
        String info = "Your proposal has passed preliminary checks.";
        StringBuilder warn = new StringBuilder();
        StringBuilder error = new StringBuilder();

        int justificationsLengthCheck = 256;

        //Count the targets
        List<ObjectIdentifier> targets = getTargets(proposalCode, null);
        if(targets.isEmpty()) {
            valid = false;
            error.append("No targets defined.<br/>");
        }

        List<ObjectIdentifier> technicalGoals = technicalGoalResource.getTechnicalGoals(proposalCode);
        if(technicalGoals.isEmpty()) {
            valid = false;
            error.append("No technical goals defined.<br/>");
        }

        List<ObjectIdentifier> observations = observationResource.getObservations(proposalCode, null, null);
        if(observations.isEmpty()) {
            valid = false;
            error.append("No observations defined.<br/>");
        } else if(cycleId != 0) {
            //Has proposal cycle submission deadline passed?
            Date now = new Date();
            Date submissionDeadline = proposalCyclesResource.getProposalCycleDetails(cycleId).submissionDeadline;
            if(submissionDeadline != null && now.after(submissionDeadline)) {
                valid = false;
                error.append("The submission deadline has passed.<br/>");
            }
        }

        try {
            //checks for the existence of a compiled Justifications PDF
            justificationsResource.downloadLatexPdf(proposalCode);

            //if here PDF exists - check the lengths of the Justifications
            int scientificLength = proposal.getScientificJustification().getText().length();
            int technicalLength = proposal.getTechnicalJustification().getText().length();

            //reminder: cannot save an empty string in justification text so an "empty" justification has 1 character
            if (scientificLength < 2) {
                error.append("No scientific justification text written.<br/>");
                valid = false;
            } else if (scientificLength < justificationsLengthCheck) {
                warn.append("Scientific justification text has ")
                        .append(scientificLength)
                        .append(" characters only. If this is correct please ignore this warning else check your scientific justification.<br/>");
            }

            if  (technicalLength < 2) {
                error.append("No technical justification text written.<br/>");
                valid = false;
            } else if (technicalLength < justificationsLengthCheck) {
                warn.append("Technical justification text has ")
                        .append(technicalLength)
                        .append(" characters only. If this is correct please ignore this warning else check your technical justification.<br/>");
            }
        } catch (WebApplicationException e) {
            valid = false;
            error.append("Justification PDF has not been generated.<br/>");
        }

        if (proposal.getAiAcknowledged() == null || !proposal.getAiAcknowledged()) {
            valid = false;
            error.append("AI usage acknowledgment is required.<br/>");
        }

        if(!valid) {
            info = "Your proposal is not ready for submission";
        }
        return (new ProposalValidation(proposalCode, proposal.getTitle(), valid, info, warn.toString(), error.toString()));
    }

    @PUT
    @Operation(summary = "change the title of an ObservingProposal")
    @Consumes(MediaType.TEXT_PLAIN)
    @RolesAllowed("default-roles-orppst")
    @Transactional(rollbackOn = {WebApplicationException.class})
    @Path(proposalRoot +"/title")
    public Response replaceTitle(
            @PathParam("proposalCode") long proposalCode,
            String replacementTitle)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = findObject(ObservingProposal.class, proposalCode);
        proposal.setTitle(replacementTitle);

        return responseWrapper(proposal.getTitle(), 201);
    }

    //********************** SUMMARY ***************************
    @PUT
    @Operation(summary = "replace the summary of an ObservingProposal")
    @Path(proposalRoot +"/summary")
    @Consumes(MediaType.TEXT_PLAIN)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response replaceSummary(@PathParam("proposalCode") long proposalCode, String replacementSummary)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = findObject(ObservingProposal.class, proposalCode);

        proposal.setSummary(replacementSummary);

        return responseWrapper(proposal.getSummary(), 201);
    }

    //********************** KIND ***************************

    @GET
    @Path(proposalRoot + "/kind")
    @Operation(summary = "get the 'kind' of ObservingProposal specified by the 'proposalCode")
    @RolesAllowed("default-roles-orppst")
    public ProposalKind getObservingProposalKind(@PathParam("proposalCode") Long proposalCode) {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = getObservingProposal(proposalCode);
        return proposal.getKind();
    }

    @PUT
    @Operation(summary = "change the 'kind' of the ObservingProposal specified, one-of: STANDARD, TOO, SURVEY")
    @Path(proposalRoot +"/kind")
    @Consumes(MediaType.TEXT_PLAIN)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response changeKind(@PathParam("proposalCode") long proposalCode, String kind)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposal = findObject(ObservingProposal.class, proposalCode);

        try{
            proposal.setKind(ProposalKind.fromValue(kind));
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(e.getMessage(), 422);
        }

        return responseWrapper(proposal.getKind(), 201);
    }

    //********************** RELATED PROPOSALS ***************************
    @PUT
    @Operation(summary = "add a RelatedProposal to the ObservingProposal specified by the 'proposalCode'")
    @Path("{proposalCode}/relatedProposals")
    @Consumes(MediaType.TEXT_PLAIN)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response addRelatedProposal(@PathParam("proposalCode") Long proposalCode,
                                       Long relatedProposalCode)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        if (proposalCode.equals(relatedProposalCode)) {
            throw new WebApplicationException(
                    "ObservingProposal cannot refer to itself as a RelatedProposal", 418);
        }

        ObservingProposal proposal = findObject(ObservingProposal.class, proposalCode);

        ObservingProposal relatedProposal = findObject(ObservingProposal.class, relatedProposalCode);

        proposal.addToRelatedProposals(new RelatedProposal(relatedProposal));

        return responseWrapper(createSynopsisFromProposal(relatedProposal), 201);
    }

    //********** Observation References ************************************

    @GET
    @Path(targetsRoot)
    @Operation(summary = "get the list of ObjectIdentifiers for the targets associated with the given ObservingProposal, optionally provide a sourceName as a query to get that particular Observation's identifier")
    @RolesAllowed("default-roles-orppst")
    public List<ObjectIdentifier> getTargets(@PathParam("proposalCode") Long proposalCode,
                                             @RestQuery String sourceName)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        if (sourceName == null) {
            return getObjectIdentifiers("SELECT t._id,t.sourceName FROM ObservingProposal o Inner Join o.targets t WHERE o._id = ?1 ORDER BY t.sourceName", proposalCode);
        } else {
            return getObjectIdentifiers("SELECT t._id,t.sourceName FROM ObservingProposal o Inner Join o.targets t WHERE o._id = ?1 and t.sourceName like ?2 ORDER BY t.sourceName", proposalCode, sourceName);
        }

    }

    @GET
    @Path (targetsRoot + "/{targetId}")
    @Operation(summary = "get a specific Target for the given ObservingProposal")
    @RolesAllowed("default-roles-orppst")
    public Target getTarget(@PathParam("proposalCode") Long proposalCode,
                            @PathParam("targetId") Long targetId)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        return findChildByQuery(ObservingProposal.class, Target.class, "targets",
                proposalCode, targetId);
    }

    @POST
    @Path(targetsRoot)
    @Operation(summary = "add a new Target to the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @ResponseStatus(201)
    @Transactional
    @RolesAllowed("default-roles-orppst")
    public Target addNewTarget(@PathParam("proposalCode") Long proposalCode, Target target)
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        return addNewChildObject(observingProposal,target, observingProposal::addToTargets);
    }

    @POST
    @Path(targetsRoot+"/uploadList")
    @Operation(summary = "upload a list of targets contained in a file to this Proposal")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response uploadTargetList(@PathParam("proposalCode") Long proposalCode,
                                     @RestForm("document") @Schema(implementation = TargetListFileReader.UploadTargetList.class)
                                     FileUpload fileUpload)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);

        List<String> currentNames = new ArrayList<>();
        for (Target target : observingProposal.getTargets()) {
            currentNames.add(target.getSourceName());
        }

        List<Target> targetList = TargetListFileReader.getTargetListFromUpload(em, currentNames, fileUpload);

        for (Target target : targetList) {
            addNewChildObject(observingProposal, target, observingProposal::addToTargets);
        }

        return responseWrapper(observingProposal.getTargets(), 200);
    }


    @DELETE
    @Path(targetsRoot+"/{targetId}")
    @Operation(summary = "remove the Target specified by 'id' from the given ObservingProposal")
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response removeTarget(@PathParam("proposalCode") Long proposalCode, @PathParam("targetId") Long targetId)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);

        List<Observation> observations = observingProposal.getObservations();

        for (Observation o : observations) {
           if( o.getTarget().getId().equals(targetId))
                throw new BadRequestException(
                        "Target cannot be deleted as it is currently referred to by at least one Observation");
            
        }

        Target target = observingProposal.getTargets().stream().filter(o -> targetId.equals(o.getId())).findAny()
                .orElseThrow(() -> new WebApplicationException(
                        String.format(NON_ASSOCIATE_ID, "Target", targetId, "ObservingProposal", proposalCode)
                ));

        return deleteChildObject(observingProposal, target, observingProposal::removeFromTargets);
    }

    @PUT
    @Path(targetsRoot+"/{targetId}")
    @Operation(summary = "replace the Target specified by 'targetId' in the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @ResponseStatus(201)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Target replaceTarget(@PathParam("proposalCode") Long proposalCode,
                                @PathParam("targetId") Long targetId,
                                Target replacementTarget)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);

        Target target = findChildByQuery(ObservingProposal.class, Target.class, "targets",
                proposalCode, targetId);

        if (target instanceof CelestialTarget && replacementTarget instanceof CelestialTarget) {
            ((CelestialTarget) target).updateUsing((CelestialTarget) replacementTarget);
        } else if (target.getClass().equals(replacementTarget.getClass())) {
            target.updateUsing(replacementTarget);
        } else {
            throw new WebApplicationException(
                    "Replacement Target must be of the same type as the existing Target", 422);
        }

        return target;
    }


    // field operations
    @GET
    @Path(fieldsRoot)
    @Operation(summary = "get the list of ObjectIdentifiers for the Fields associated with the given ObservingProposal, optionally provide a name as a query to get that particular Fields's identifier")
    @RolesAllowed("default-roles-orppst")
    public List<ObjectIdentifier> getFields(@PathParam("proposalCode") Long proposalCode,
                                            @RestQuery String fieldName)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        if (fieldName == null) {
            return getObjectIdentifiers("SELECT t._id,t.name FROM ObservingProposal o Inner Join o.fields t WHERE o._id = ?1 ORDER BY t.name", proposalCode);
        } else {
            return getObjectIdentifiers("SELECT t._id,t.name FROM ObservingProposal o Inner Join o.fields t WHERE o._id = ?1 and t.name like ?2 ORDER BY t.name", proposalCode, fieldName);
        }

    }

    @GET
    @Path(fieldsRoot+"/{fieldId}")
    @Operation(summary = "get the Field specified by the 'fieldId' in the given proposal")
    @RolesAllowed("default-roles-orppst")
    public Field getField(@PathParam("proposalCode") Long proposalCode,
                          @PathParam("fieldId") Long fieldId)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        return findChildByQuery(ObservingProposal.class, Field.class, "fields",
                proposalCode, fieldId);
    }

    @PUT
    @Path(fieldsRoot+"/{fieldId}/name")
    @Operation(summary = "change the name of the specified field")
    @Consumes(MediaType.TEXT_PLAIN)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response changeFieldName(@PathParam("proposalCode") Long proposalCode,
                                    @PathParam("fieldId") Long fieldId,
                                    String replacementName)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Field field = findChildByQuery(ObservingProposal.class, Field.class, "fields",
                proposalCode, fieldId);

        field.setName(replacementName);

        return responseWrapper(field, 200);
    }


    @POST
    @Path(fieldsRoot)
    @Operation(summary = "add a new Field to the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @ResponseStatus(201)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Field addNewField(@PathParam("proposalCode") Long proposalCode,
                             Field field)
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        return addNewChildObject(observingProposal, field, observingProposal::addToFields);
    }

    @DELETE
    @Path(fieldsRoot+"/{fieldId}")
    @Operation(summary = "remove the Field specified by 'id' from the given ObservingProposal")
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public Response removeField(@PathParam("proposalCode") Long proposalCode, @PathParam("fieldId") Long fieldId)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);

        Field field = observingProposal.getFields().stream().filter(o -> fieldId.equals(o.getId())).findAny()
                .orElseThrow(() -> new WebApplicationException(
                        String.format(NON_ASSOCIATE_ID, "Field", fieldId, "ObservingProposal", proposalCode)
                ));
        observingProposal.removeFromFields(field);

        removeObject(Field.class, fieldId);

        return responseWrapper(observingProposal, 201);
    }

    //********************** EXPORT ***************************
    @GET
    @Operation(summary="export a proposal as a file")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    @Path(proposalRoot+"/export")
    @RolesAllowed("default-roles-orppst")
    public Response exportProposal(@PathParam("proposalCode")Long proposalCode)
            throws WebApplicationException {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposalForExport = singleObservingProposal(proposalCode);

        return Response
                .status(Response.Status.OK)
                .header("Content-Disposition", "attachment;filename=" + "proposal.json")
                .entity(writeAsJsonString(proposalForExport))
                .build();
    }

    @GET
    @Operation(summary="export a proposal as a zip file containing proposal.json, mapped to the standard upstream IVOA ProposalDM")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    @Path(proposalRoot+"/export-std")
    @RolesAllowed("default-roles-orppst")
    public Response exportProposalStandard(@PathParam("proposalCode")Long proposalCode)
            throws WebApplicationException, IOException {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposalForExport = singleObservingProposal(proposalCode);

        String filename = "Export."
                + proposalForExport.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_")
                    .substring(0, Math.min(proposalForExport.getTitle().length(), 30))
                + ".zip";

        //build the zip in memory
        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (ZipOutputStream zipOs = new ZipOutputStream(zipBytes)) {
            zipOs.putNextEntry(new ZipEntry("proposal.json"));
            zipOs.write(standardProposalMapper.exportStandard(proposalForExport).getBytes());
            zipOs.closeEntry();
            for(SupportingDocument doc: proposalForExport.getSupportingDocuments()) {
                zipOs.putNextEntry(new ZipEntry(doc.getTitle()));
                Files.copy(proposalDocumentStore.fetchFile(
                    proposalDocumentStore.getSupportingDocumentsPath(proposalForExport.getId())
                    + doc.getTitle()).toPath(),
                    zipOs);
                zipOs.closeEntry();
            }
        }

        return Response.ok(zipBytes.toByteArray())
                .header("Content-Disposition", "attachment; filename=" + filename)
                .build();
    }

    private void overviewHTMLDocument(AbstractProposal proposal, boolean excludeInvestigators) throws IOException {

        String html = "<!DOCTYPE html>\n" +
                "<html>\n" +
                "<head>\n" +
                "<meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\">\n" +
                "<link rel=\"stylesheet\" href=\"https://cdn.jsdelivr.net/npm/bootstrap@4.0.0/dist/css/bootstrap.min.css\" integrity=\"sha384-Gn5384xqQ1aoWXA+058RXPxPg6fy4IWvTNh0E263XmFcJlSAwiGgFAW/dAiS6JXm\" crossorigin=\"anonymous\">\n" +
                "</head>\n" +
                "<body style=\"padding:2%\">\n" +
                    "<h1>" + htmlEsc(proposal.getTitle()) + "</h1><br/>\n";

        if (!excludeInvestigators) {
            html += investigatorsTable(proposal.getInvestigators()) + "<br/>\n";

        }

        html += "<h3>Summary</h3>\n" +
            "<p>" + htmlEsc(proposal.getSummary()).replace("\n", "<br/>\n") + "</p><br/>\n" +
            extraJustificationsSection(proposal) +
            targetsTable(proposal.getTargets()) + "<br/>\n" +
            technicalGoalsTable(proposal.getTechnicalGoals()) +  "<br/>\n" +
            observationsTable(proposal.getObservations()) +
            "</body>\n" + "</html>\n";

        proposalDocumentStore.writeStringToFile(html, proposal.getId() + "/Overview.html");
    }

    private String extraJustificationsSection(AbstractProposal proposal) {
        StringBuilder sb = new StringBuilder();
        Object[][] entries = {
            {"e-MERLIN justification", proposal.getEMerlin()},
            {"e-EVN justification", proposal.getEVlbi()},
            {"Triggered observations justification", proposal.getTriggered()}
        };
        for (Object[] entry : entries) {
            ExtraRequirementJustification erj = (ExtraRequirementJustification) entry[1];
            if (erj != null && erj.getIsActive()) {
                sb.append("<h3>").append(htmlEsc((String) entry[0])).append("</h3>\n")
                  .append("<p>").append(htmlEsc(erj.getJustification()).replace("\n", "<br/>\n")).append("</p><br/>\n");
            }
        }
        return sb.toString();
    }

    static final String beginRow = "<tr><td>";
    static final String tableDelim = "</td><td>";
    static final String headDelim = "</th><th>";
    static final String endRow = "</td></tr>\n";
    static final String startTable = "<table class=\"table\">\n";
    static final String endTable = "</tbody>\n</table>\n";
    static final String beginHead = "<thead class=\"thead-light\">\n<tr><th>";
    static final String endHead = "</th></tr>\n</thead>\n<tbody>\n";

    private String htmlHeader(String input)
    {
        return "<h3>" + input + "</h3>\n";
    }


    private String htmlEsc(String input)
    {
        if(input == null || input.isEmpty()) {
            return "Not set";
        }

        return input.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "\\\"");
    }

    static Map<String, String> unitAbbr = Map.of(
            "microarcsec", "uas",
            "milliarcsec", "mas",
            "arcsec", "arcsec",
            "arcmin", "arcmin",
            "milliradians", "mrad",
            "degrees", "degrees",
            "microJansky", "uJy",
            "milliJansky", "mJy",
            "Jansky", "Jy"
    );

    private String unitAsShortString(RealQuantity unit) {
        if(unit.getUnit().value().length() <= 4) {
            return unit.getUnit().value();
        }
        if(unitAbbr.containsKey(unit.getUnit().value())) {
            return unitAbbr.get(unit.getUnit().value());
        } else {
            return unit.getUnit().value();
        }
    }

    private String quantityString(RealQuantity quantity) {
        if(quantity == null) {
            return "Not set";
        }

        return (quantity.getValue().toString() +
                "  " +
                unitAsShortString(quantity));
    }

    private String targetsTable(List<Target> targets) {
        try {
            StringBuilder proposalTargets = new StringBuilder(startTable);
            proposalTargets.append(htmlHeader("Sources"));
            proposalTargets.append(beginHead)
                    .append("Name").append(headDelim)
                    .append("Frame").append(headDelim)
                    .append("Epoch").append(headDelim)
                    .append("Lat").append(headDelim)
                    .append("Lon").append(endHead);
            for (Target target : targets) {
                if (target.getClass() == CelestialTarget.class) {
                    CelestialTarget tt = (CelestialTarget) target;
                    proposalTargets.append(beginRow)
                            .append(htmlEsc(tt.getSourceName())).append(tableDelim);

                    if (tt.getSourceCoordinates().getCoordSys() != null
                            && tt.getSourceCoordinates().getCoordSys().getFrame() != null
                            && tt.getSourceCoordinates().getCoordSys().getFrame().getSpaceRefFrame() != null)
                        proposalTargets
                                .append(htmlEsc(tt.getSourceCoordinates()
                                        .getCoordSys()
                                        .getFrame()
                                        .getSpaceRefFrame()))
                                .append(tableDelim);
                    else
                        proposalTargets.append("Unknown").append(tableDelim);

                    proposalTargets.append(htmlEsc(tt.getPositionEpoch().value())).append(tableDelim)
                            .append(htmlEsc(tt.getSourceCoordinates().getLat().getValue().toString())).append(tableDelim)
                            .append(htmlEsc(tt.getSourceCoordinates().getLon().getValue().toString())).append(endRow);
                } else {
                    proposalTargets.append(beginRow)
                            .append("Unknown").append(tableDelim)
                            .append("Unknown").append(tableDelim)
                            .append("Unknown").append(tableDelim)
                            .append("Unknown").append(tableDelim)
                            .append("Unknown").append(endRow);
                }
            }
            proposalTargets.append(endTable);
            return proposalTargets.toString();
        }
        catch (Exception e) {
            System.err.println(e.getMessage());
            return "Unable to generate targets table - please see admin";
        }
    }

    private String investigatorsTable(List<Investigator> investigators) {
        StringBuilder proposalInvestigators = new StringBuilder(startTable);
        proposalInvestigators.append(htmlHeader("Investigators"));
        proposalInvestigators.append(beginHead)
                .append("Name").append(headDelim)
                .append("email").append(headDelim)
                .append("Institute").append(headDelim)
                .append("for PHD").append(endHead);
        for(Investigator investigator : investigators) {
            proposalInvestigators.append(beginRow)
                    .append(htmlEsc(investigator.getPerson().getFullName()))
                    .append(tableDelim).append(htmlEsc(investigator.getPerson().getEMail()))
                    .append(tableDelim).append(htmlEsc(investigator.getPerson().getHomeInstitute().getName()))
                    .append(tableDelim).append(investigator.getForPhD()!=null?investigator.getForPhD()==true?"Yes":"No":"No")
                    .append(endRow);
        }
        proposalInvestigators.append(endTable);
        return proposalInvestigators.toString();
    }

    private String technicalGoalsTable(List<TechnicalGoal> technicalGoals) {
        StringBuilder proposalTechnicalGoals = new StringBuilder(startTable);
        proposalTechnicalGoals.append(htmlHeader("Technical goals"));
        proposalTechnicalGoals.append(beginHead).append("ID")
            .append(headDelim).append("Angular resolution")
            .append(headDelim).append("Largest scale")
            .append(headDelim).append("Sensitivity")
            .append(headDelim).append("Dynamic range")
            .append(headDelim).append("Field of view")
            .append(headDelim).append("Cross hand").append(endHead);

        for(TechnicalGoal technicalGoal : technicalGoals) {
            proposalTechnicalGoals.append(beginRow)
                    .append(technicalGoal.getId())
                    .append(tableDelim)
                    .append(quantityString(technicalGoal.getPerformance().getDesiredAngularResolution()))
                    .append(tableDelim)
                    .append(quantityString(technicalGoal.getPerformance().getDesiredLargestScale()))
                    .append(tableDelim)
                    .append(quantityString(technicalGoal.getPerformance().getDesiredSensitivity()))
                    .append(tableDelim)
                    .append(quantityString(technicalGoal.getPerformance().getDesiredDynamicRange()))
                    .append(tableDelim)
                    .append(technicalGoal.getCorrelatorParameters()!=null?quantityString(technicalGoal.getCorrelatorParameters().getFieldOfView()):"?")
                    .append(tableDelim)
                    .append(technicalGoal.getCorrelatorParameters()!=null?(technicalGoal.getCorrelatorParameters().getDoCrossHands()?"Yes":"No"):"?")
                    .append(endRow);

            // pulsar gates subtable
            if (technicalGoal.getCorrelatorParameters() != null
                    && technicalGoal.getCorrelatorParameters().getPulsarGates() != null
                    && !technicalGoal.getCorrelatorParameters().getPulsarGates().isEmpty()) {
                proposalTechnicalGoals.append("<tr><td style=\"padding-left:2em\">Pulsar gates</td><td colspan=\"6\">")
                        .append(pulsarGatesSubtable(technicalGoal.getCorrelatorParameters().getPulsarGates()))
                        .append("</td></tr>\n");
            }

            // spectral lines subtable
            if (technicalGoal.getSpectralLine() != null
                    && !technicalGoal.getSpectralLine().isEmpty()) {
                proposalTechnicalGoals.append("<tr><td style=\"padding-left:2em\">Spectral lines</td><td colspan=\"6\">")
                        .append(spectralLinesSubtable(technicalGoal.getSpectralLine()))
                        .append("</td></tr>\n");
            }
        }
        proposalTechnicalGoals.append(endTable);
        return proposalTechnicalGoals.toString();
    }

    private String pulsarGatesSubtable(List<PulsarGate> gates) {
        StringBuilder sb = new StringBuilder(startTable);
        sb.append(beginHead).append("Phase start").append(headDelim)
                .append("Phase end").append(headDelim)
                .append("Number of bins").append(endHead);
        for (PulsarGate gate : gates) {
            sb.append(beginRow)
                    .append(quantityString(gate.getPhaseStart())).append(tableDelim)
                    .append(quantityString(gate.getPhaseEnd())).append(tableDelim)
                    .append(gate.getNumberOfBins() != null ? gate.getNumberOfBins() : "Not set")
                    .append(endRow);
        }
        sb.append(endTable);
        return sb.toString();
    }

    private String spectralLinesSubtable(List<EVNSpectralLine> lines) {
        StringBuilder sb = new StringBuilder(startTable);
        sb.append(beginHead).append("Rest frequency").append(headDelim)
                .append("Shift").append(headDelim)
                .append("Range").append(headDelim)
                .append("Resolution").append(endHead);
        for (EVNSpectralLine line : lines) {
            sb.append(beginRow)
                    .append(quantityString(line.getRestFrequency())).append(tableDelim)
                    .append(quantityString(line.getShift())).append(tableDelim)
                    .append(quantityString(line.getRange())).append(tableDelim)
                    .append(quantityString(line.getResolution()))
                    .append(endRow);
        }
        sb.append(endTable);
        return sb.toString();
    }

    private String targetNamesTable(List<Target> targets) {
        StringBuilder namesTable = new StringBuilder(startTable);
        for(Target target : targets) {
            if(target.getClass() == CelestialTarget.class) {
                CelestialTarget tt = (CelestialTarget) target;
                namesTable.append(beginRow)
                        .append(htmlEsc(tt.getSourceName()))
                        .append(endRow);
            }
        }
        namesTable.append(endTable);

        return namesTable.toString();
    }

    private String timingWindowsTable(List<ObservingConstraint> timings) {
        if(timings.isEmpty()) {
            return "None";
        }
        StringBuilder timingsTable = new StringBuilder(startTable);
        timingsTable.append(beginHead).append("Start").append(headDelim).append("End")
                .append(headDelim).append("Exclude range").append(endHead);
        for(ObservingConstraint constraint : timings) {
            if(constraint.getClass() == TimingWindow.class) {
                TimingWindow window = (TimingWindow) constraint;
                timingsTable.append(beginRow)
                        .append(window.getStartTime()).append(tableDelim)
                        .append(window.getEndTime()).append(tableDelim)
                        .append(window.getIsAvoidConstraint() ? "Yes" : "No").append(endRow);
                if(!window.getNote().isEmpty()) {
                    timingsTable.append("<tr><td colspan=\"3\">")
                            .append(htmlEsc(window.getNote()))
                            .append(endRow);
                }
            }
        }

        timingsTable.append(endTable);
        return timingsTable.toString();
    }

    private String observationsTable(List<Observation> observations) {
        StringBuilder result = new StringBuilder();

        // separate observations by type
        List<Observation> targetObs = new ArrayList<>();
        List<Observation> calibObs = new ArrayList<>();
        for (Observation obs : observations) {
            if (obs instanceof VlbiObservation) {
                targetObs.add(obs);
            } else if (obs instanceof CalibrationObservation) {
                calibObs.add(obs);
            }
        }

        if (!targetObs.isEmpty()) {
            result.append(targetObservationsTable(targetObs));
        }
        if (!calibObs.isEmpty()) {
            result.append(calibrationObservationsTable(calibObs));
        }

        return result.toString();
    }

    private String targetObservationsTable(List<Observation> observations) {
        StringBuilder sb = new StringBuilder();
        sb.append(htmlHeader("Target observations"));
        sb.append(startTable);
        sb.append(beginHead).append("Target").append(headDelim)
                .append("Phase reference").append(headDelim)
                .append("Check sources").append(headDelim)
                .append("#multi-phase centers").append(headDelim)
                .append("Technical goal").append(headDelim)
                .append("#epochs").append(headDelim)
                .append("Cadence").append(headDelim)
                .append("PlanObs").append(endHead);

        for (Observation obs : observations) {
            VlbiObservation vlbi = (VlbiObservation) obs;
            List<Target> mpc = vlbi.getMultiPhaseCenter();
            Monitoring mon = obs.getMonitoring();
            sb.append(beginRow)
                    .append(targetNamesTable(Arrays.asList(obs.getTarget()))).append(tableDelim)
                    .append(targetNamesTable(vlbi.getPhaseReference())).append(tableDelim)
                    .append(targetNamesTable(vlbi.getCheckSource())).append(tableDelim)
                    .append(mpc != null && mpc.size() != 0? mpc.size() : "").append(tableDelim)
                    .append(obs.getTechnicalGoal().getId()).append(tableDelim)
                    .append(mon != null && mon.getNumberOfEpochs() != null ? mon.getNumberOfEpochs() : "").append(tableDelim)
                    .append(mon != null ? htmlEsc(mon.getCadenceDescription()) : "").append(tableDelim)
                    .append(obs.getRequestedResources() != null && obs.getRequestedResources().getPlanObsConfig() != null && !obs.getRequestedResources().getPlanObsConfig().isEmpty()
                        ? "<a href=\"https://planobs.jive.eu/" + htmlEsc(obs.getRequestedResources().getPlanObsConfig()) + "\">link</a>"
                        : "")
                    .append(endRow);

            // time constraints subtable
            if (obs.getConstraints() != null && !obs.getConstraints().isEmpty()) {
                sb.append("<tr><td style=\"padding-left:2em\">Time constraints</td><td colspan=\"6\">")
                        .append(timingWindowsTable(obs.getConstraints()))
                        .append("</td></tr>\n");
            }
        }
        sb.append(endTable);
        return sb.toString();
    }

    private String calibrationObservationsTable(List<Observation> observations) {
        StringBuilder sb = new StringBuilder();
        sb.append(htmlHeader("Calibration observations"));
        sb.append(startTable);
        sb.append(beginHead).append("Intents").append(headDelim)
                .append("Target").append(headDelim)
                .append("Technical goal").append(headDelim)
                .append("#epochs").append(headDelim)
                .append("Cadence").append(headDelim)
                .append("PlanObs").append(endHead);

        for (Observation obs : observations) {
            CalibrationObservation calib = (CalibrationObservation) obs;
            Monitoring mon = obs.getMonitoring();

            // build intents string
            StringBuilder intents = new StringBuilder();
            if (calib.getIntents() != null) {
                for (CalibrationTarget_intendedUse intent : calib.getIntents()) {
                    if (intents.length() > 0) intents.append(", ");
                    intents.append(intent.value());
                }
            }

            sb.append(beginRow)
                    .append(htmlEsc(intents.toString())).append(tableDelim)
                    .append(targetNamesTable(Arrays.asList(obs.getTarget()))).append(tableDelim)
                    .append(obs.getTechnicalGoal().getId()).append(tableDelim)
                    .append(mon != null && mon.getNumberOfEpochs() != null ? mon.getNumberOfEpochs() : "").append(tableDelim)
                    .append(mon != null ? htmlEsc(mon.getCadenceDescription()) : "").append(tableDelim)
                    .append(obs.getRequestedResources() != null && obs.getRequestedResources().getPlanObsConfig() != null && !obs.getRequestedResources().getPlanObsConfig().isEmpty()
                        ? "<a href=\"https://planobs.jive.eu/" + htmlEsc(obs.getRequestedResources().getPlanObsConfig()) + "\">link</a>"
                        : "")
                    .append(endRow);

            // time constraints subtable
            if (obs.getConstraints() != null && !obs.getConstraints().isEmpty()) {
                sb.append("<tr><td style=\"padding-left:2em\">Time constraints</td><td colspan=\"5\">")
                        .append(timingWindowsTable(obs.getConstraints()))
                        .append("</td></tr>\n");
            }
        }
        sb.append(endTable);
        return sb.toString();
    }


    public File CreateZipFile(String zipFileName, AbstractProposal proposal, boolean anonymise, boolean genericExportFilenames) throws IOException {
        // Create zip file
        File myZipFile = new File(zipFileName);
        ZipOutputStream zipOs = new ZipOutputStream(new FileOutputStream(myZipFile));
        String projFilename = "proposal";

        // Write proposal data (if given)
        if(proposal != null) {
            if (proposal instanceof SubmittedProposal) {
                projFilename = ((SubmittedProposal) proposal).getProposalCode() + "."
                        + proposal.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_")
                        .substring(0, Math.min(proposal.getTitle().length(), 30));
            }
            if (proposal instanceof ObservingProposal) {
                projFilename = proposal.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_")
                        .substring(0, Math.min(proposal.getTitle().length(), 30));
            }

            if(!anonymise) {
                //json of Proposal
                ByteArrayInputStream bais = new ByteArrayInputStream(writeAsJsonString(proposal).getBytes());
                zipOs.putNextEntry(new ZipEntry(genericExportFilenames?"proposal.json":projFilename+ ".json"));

                byte[] bytes = new byte[1024];
                int length;
                while ((length = bais.read(bytes)) >= 0) {
                    zipOs.write(bytes, 0, length);
                }
                bais.close();

                zipOs.flush();
                zipOs.closeEntry();
            }

            // HTML overview page
            overviewHTMLDocument(proposal, anonymise);
            zipOs.putNextEntry(new ZipEntry(genericExportFilenames?"Overview.html":projFilename + ".html"));
            Files.copy(proposalDocumentStore.fetchFile(proposal.getId() + "/Overview.html").toPath(), zipOs);
            zipOs.flush();
            zipOs.closeEntry();

            // Add all supporting documents unless anonymised, then only add compiled justification
            for(SupportingDocument doc: proposal.getSupportingDocuments()) {
                // If anonymise is true, only include the compiled justifications pdf
                if(!anonymise || doc.getTitle().equals(justificationsResource.jobName+".pdf")) {
                    // If genericExportFilenames is false, rename compiled justifications pdf
                    if(!genericExportFilenames && doc.getTitle().equals(justificationsResource.jobName+".pdf"))
                        zipOs.putNextEntry(new ZipEntry(projFilename + ".pdf"));
                     else
                        zipOs.putNextEntry(new ZipEntry(doc.getTitle()));

                    Files.copy(proposalDocumentStore.fetchFile(
                            proposalDocumentStore.getSupportingDocumentsPath(proposal.getId())
                                        + doc.getTitle()).toPath(),
                                zipOs);
                    zipOs.flush();
                    zipOs.closeEntry();
                }
            }
        }

        zipOs.finish();

        return myZipFile;
    }

    @GET
    @Operation(summary="export a proposal and any supporting documents as a zip file")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    @Path(proposalRoot+"/exportZip")
    @RolesAllowed("default-roles-orppst")
    public Response exportProposalZip(@PathParam("proposalCode")Long proposalCode)
            throws WebApplicationException, IOException {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposalForExport = singleObservingProposal(proposalCode);
        String filename = "Export."
                + proposalForExport.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_")
                    .substring(0,  Math.min(proposalForExport.getTitle().length(), 30))
                + ".zip";

        File myZipFile = CreateZipFile(proposalDocumentStore.getStoreRoot() + proposalCode.toString()
                + "/" + filename,  proposalForExport, false, true);

        return Response.ok(myZipFile)
                .header("Content-Disposition", "attachment; filename=" + filename)
                .build();
    }

    @GET
    @Operation(summary="export the proposal as a single summary pdf containing the overview, " +
            "the compiled justifications and (eventually) appended PlanObs output")
    @Produces("application/pdf")
    @Path(proposalRoot+"/exportSummaryPdf")
    @RolesAllowed("default-roles-orppst")
    public Response exportProposalSummaryPdf(@PathParam("proposalCode")Long proposalCode)
            throws WebApplicationException, IOException {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal proposalForExport = singleObservingProposal(proposalCode);
        String filename = "Summary."
                + proposalForExport.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_")
                    .substring(0,  Math.min(proposalForExport.getTitle().length(), 30))
                + ".pdf";

        return Response.ok(createSummaryPdf(proposalForExport))
                .header("Content-Disposition", "attachment; filename=" + filename)
                .build();
    }

    private File createSummaryPdf(ObservingProposal proposal)
            throws WebApplicationException, IOException {
        Long proposalCode = proposal.getId();

        //the justifications are compiled inline, so they must exist and be latex format
        justificationsResource.justificationIsLatex(proposalCode);

        Set<String> bibFileList = proposalDocumentStore.listFilesIn(
                proposalDocumentStore.getSupportingDocumentsPath(proposalCode),
                Collections.singletonList("bib")
        );

        //this shouldn't happen but check anyway
        if (bibFileList.size() > 1) {
            throw new WebApplicationException("Multiple bib files found");
        }

        //Gather together everything needed to successfully compile PDF output.
        //The working directory is shared with the justifications compilation;
        //the template filename distinguishes the summary document.
        String workingDirectory = proposalDocumentStore.createLatexWorkingDirectory(
                proposalCode,
                latexEsc(proposal.getTitle()),
                null,
                proposal.getScientificJustification().getText(),
                proposal.getTechnicalJustification().getText(),
                "summaryTemplate.tex",
                bibFileList.isEmpty() ? null : bibFileList.iterator().next()
        );

        //files generated here are consumed by summaryTemplate.tex
        writeOverviewTex(proposal);
        writeBibliographyTex(proposalCode, !bibFileList.isEmpty());
        writePlanObsSectionTex(proposal);

        File mainTex = proposalDocumentStore.fetchFile(
                proposalDocumentStore.getJustificationsPath(proposalCode) + "main.tex");

        ProcessBuilder processBuilder =
                justificationsResource.getLatexmkProcessBuilder(mainTex.getAbsolutePath(), "summary");

        try {
            Process process = processBuilder.start();

            int exitCode = process.waitFor();

            File logFile = proposalDocumentStore
                    .fetchFile(proposalDocumentStore.getJustificationsPath(proposalCode)
                            + "out/summary.log");

            if (exitCode != 0) {
                StringBuilder errorsStringBuilder = new StringBuilder()
                        .append("You have LaTeX compilation errors:\n")
                        .append(String.join("\n", justificationsResource.scanLogForErrors(logFile)));

                //also check the BibTex log file for problems, if it exists
                File bibTexLogFile = proposalDocumentStore.fetchFile(
                        proposalDocumentStore.getJustificationsPath(proposalCode)
                                + "out/summary.blg");

                if (bibTexLogFile.exists()) {
                    List<String> bibTexWarnings = justificationsResource.scanBibTexLogForDetails(
                            Files.readString(bibTexLogFile.toPath()));

                    if (!bibTexWarnings.isEmpty()) {
                        errorsStringBuilder
                                .append("\nYour bibliography file has issues (renamed to 'refs.bib' for compilation):\n")
                                .append(String.join("\n", bibTexWarnings));
                    }
                }
                FileUtils.deleteDirectory(new File(workingDirectory)); //clean up latex working directory
                throw new WebApplicationException(errorsStringBuilder.toString(), 422);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebApplicationException(e.getMessage());
        }

        //here if successful latex compilation
        File output = proposalDocumentStore
                .fetchFile(proposalDocumentStore.getJustificationsPath(proposalCode) + "out/summary.pdf");

        if (!output.exists()) {
            FileUtils.deleteDirectory(new File(workingDirectory));
            throw new WebApplicationException("summary.pdf was not produced by latexmk", 500);
        }

        File summaryPdf = proposalDocumentStore.fetchFile(proposalCode + "/Summary.pdf");
        Files.copy(output.toPath(), summaryPdf.toPath(), StandardCopyOption.REPLACE_EXISTING);

        //clean up the workingDirectory
        FileUtils.deleteDirectory(new File(workingDirectory));

        return summaryPdf;
    }

    private String latexHeader(String input)
    {
        return "\\subsection*{" + input + "}\n";
    }

    private String latexEsc(String input)
    {
        if(input == null || input.isEmpty()) {
            return "Not set";
        }

        return input.replace("\\", "\\textbackslash{}")
                .replace("&", "\\&")
                .replace("%", "\\%")
                .replace("$", "\\$")
                .replace("#", "\\#")
                .replace("_", "\\_")
                .replace("{", "\\{")
                .replace("}", "\\}")
                .replace("~", "\\textasciitilde{}")
                .replace("^", "\\textasciicircum{}");
    }

    private String latexEscMultiline(String input)
    {
        return latexEsc(input).replace("\r\n", "\n").replace("\n", "\\par\n");
    }

    /**
     * Writes the proposal overview as LaTeX to "overview.tex" in the latex working directory,
     * for inclusion in the summary pdf. Mirrors the content of the HTML overview document.
     * @param proposal the proposal to describe
     * @throws IOException if the file cannot be written
     */
    private void writeOverviewTex(AbstractProposal proposal) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("\\section*{").append(latexEsc(proposal.getTitle())).append("}\n");

        sb.append(latexHeader("Investigators"));
        sb.append(investigatorsLatexTable(proposal.getInvestigators()));

        sb.append(latexHeader("Summary"));
        sb.append(latexEscMultiline(proposal.getSummary())).append("\n\n");

        sb.append(extraJustificationsLatex(proposal));

        sb.append(latexHeader("Sources"));
        sb.append(targetsLatexTable(proposal.getTargets()));

        sb.append(observationsLatex(proposal.getObservations()));

        proposalDocumentStore.writeStringToFile(sb.toString(),
                proposalDocumentStore.getJustificationsPath(proposal.getId()) + "overview.tex");
    }

    private String extraJustificationsLatex(AbstractProposal proposal) {
        StringBuilder sb = new StringBuilder();
        Object[][] entries = {
            {"e-MERLIN justification", proposal.getEMerlin()},
            {"e-EVN justification", proposal.getEVlbi()},
            {"Triggered observations justification", proposal.getTriggered()}
        };
        for (Object[] entry : entries) {
            ExtraRequirementJustification erj = (ExtraRequirementJustification) entry[1];
            if (erj != null && erj.getIsActive()) {
                sb.append(latexHeader((String) entry[0]))
                  .append(latexEscMultiline(erj.getJustification())).append("\n\n");
            }
        }
        return sb.toString();
    }

    private String investigatorsLatexTable(List<Investigator> investigators) {
        StringBuilder sb = new StringBuilder();
        sb.append("\\begin{longtable}{|p{4cm}|p{5cm}|p{4.5cm}|p{1.5cm}|}\n")
                .append("\\hline\n")
                .append("\\rowcolor{gray!20}\n\\textbf{Name} & \\textbf{email} & \\textbf{Institute} & \\textbf{for PHD} \\\\\n")
                .append("\\hline\n\\endhead\n");
        for(Investigator investigator : investigators) {
            sb.append("\\rowcolor{white}\n")
                    .append(latexEsc(investigator.getPerson().getFullName()))
                    .append(" & ").append(latexEsc(investigator.getPerson().getEMail()))
                    .append(" & ").append(latexEsc(investigator.getPerson().getHomeInstitute().getName()))
                    .append(" & ").append(investigator.getForPhD()!=null&&investigator.getForPhD()?"Yes":"No")
                    .append(" \\\\\n\\hline\n");
        }
        sb.append("\\end{longtable}\n");
        return sb.toString();
    }

    private String targetsLatexTable(List<Target> targets) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("\\begin{longtable}{|p{4cm}|p{2.5cm}|p{2cm}|p{3cm}|p{3cm}|}\n")
                    .append("\\hline\n")
                    .append("\\rowcolor{gray!20}\n\\textbf{Name} & \\textbf{Frame} & \\textbf{Epoch} & \\textbf{Lat} & \\textbf{Lon} \\\\\n")
                    .append("\\hline\n\\endhead\n");
            for (Target target : targets) {
                if (target.getClass() == CelestialTarget.class) {
                    CelestialTarget tt = (CelestialTarget) target;
                    sb.append("\\rowcolor{white}\n")
                            .append(latexEsc(tt.getSourceName())).append(" & ");

                    if (tt.getSourceCoordinates().getCoordSys() != null
                            && tt.getSourceCoordinates().getCoordSys().getFrame() != null
                            && tt.getSourceCoordinates().getCoordSys().getFrame().getSpaceRefFrame() != null)
                        sb.append(latexEsc(tt.getSourceCoordinates()
                                .getCoordSys()
                                .getFrame()
                                .getSpaceRefFrame()));
                    else
                        sb.append("Unknown");

                    sb.append(" & ").append(latexEsc(tt.getPositionEpoch().value()))
                            .append(" & ").append(latexEsc(tt.getSourceCoordinates().getLat().getValue().toString()))
                            .append(" & ").append(latexEsc(tt.getSourceCoordinates().getLon().getValue().toString()))
                            .append(" \\\\\n\\hline\n");
                } else {
                    sb.append("\\rowcolor{white}\nUnknown & Unknown & Unknown & Unknown & Unknown \\\\\n\\hline\n");
                }
            }
            sb.append("\\end{longtable}\n");
            return sb.toString();
        }
        catch (Exception e) {
            System.err.println(e.getMessage());
            return "Unable to generate targets table - please see admin";
        }
    }

    /** A bold unnumbered mini-heading for use inside a subsubsection (above a table). */
    private String miniHeading(String text) {
        return "\\medskip\\par\\noindent\\textbf{" + text + "}\\par\\smallskip\n";
    }

    /**
     * A two-column field/value table with bold field names; values must already be
     * LaTeX-formatted (escaped text or commands such as \\href).
     */
    private String fieldValueTable(List<String[]> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("\\begin{tabular}{|p{4cm}|p{11cm}|}\n\\hline\n");
        for (String[] row : rows) {
            sb.append("\\cellcolor{gray!20}\\textbf{").append(row[0]).append("} & ")
                    .append(row[1]).append(" \\\\\n\\hline\n");
        }
        sb.append("\\end{tabular}\n");
        return sb.toString();
    }

    /**
     * The full technical goal of one observation as a field/value table followed by
     * flat tables for its pulsar gates and spectral lines. Rendered inside each
     * observation subsubsection, so a shared goal is printed once per observation.
     */
    private String technicalGoalDetailLatex(TechnicalGoal technicalGoal) {
        StringBuilder sb = new StringBuilder();
        sb.append(miniHeading("Technical goal"));
        if (technicalGoal == null) {
            return sb.append("\\emph{No technical goal set}\n").toString();
        }

        PerformanceParameters performance = technicalGoal.getPerformance();
        CorrelatorParameters correlator = technicalGoal.getCorrelatorParameters();
        sb.append(fieldValueTable(List.of(
                new String[]{"Angular resolution", performance != null
                        ? latexEsc(quantityString(performance.getDesiredAngularResolution())) : "Not set"},
                new String[]{"Largest scale", performance != null
                        ? latexEsc(quantityString(performance.getDesiredLargestScale())) : "Not set"},
                new String[]{"Sensitivity", performance != null
                        ? latexEsc(quantityString(performance.getDesiredSensitivity())) : "Not set"},
                new String[]{"Dynamic range", performance != null
                        ? latexEsc(quantityString(performance.getDesiredDynamicRange())) : "Not set"},
                new String[]{"Field of view", correlator != null
                        ? latexEsc(quantityString(correlator.getFieldOfView())) : "?"},
                new String[]{"Cross hand", correlator != null
                        ? (correlator.getDoCrossHands() ? "Yes" : "No") : "?"}
        )));

        if (correlator != null && correlator.getPulsarGates() != null
                && !correlator.getPulsarGates().isEmpty()) {
            sb.append(miniHeading("Pulsar gates"))
                    .append(pulsarGatesLatexTable(correlator.getPulsarGates()));
        }
        if (technicalGoal.getSpectralLine() != null
                && !technicalGoal.getSpectralLine().isEmpty()) {
            sb.append(miniHeading("Spectral lines"))
                    .append(spectralLinesLatexTable(technicalGoal.getSpectralLine()));
        }
        return sb.toString();
    }

    private String pulsarGatesLatexTable(List<PulsarGate> gates) {
        StringBuilder sb = new StringBuilder();
        sb.append("\\begin{tabular}{|p{4cm}|p{4cm}|p{4cm}|}\n")
                .append("\\hline\n")
                .append("\\rowcolor{gray!20}\n\\textbf{Phase start} & \\textbf{Phase end} & \\textbf{Number of bins} \\\\\n\\hline\n");
        for (PulsarGate gate : gates) {
            sb.append("\\rowcolor{white}\n")
                    .append(latexEsc(quantityString(gate.getPhaseStart())))
                    .append(" & ").append(latexEsc(quantityString(gate.getPhaseEnd())))
                    .append(" & ").append(gate.getNumberOfBins() != null ? gate.getNumberOfBins() : "Not set")
                    .append(" \\\\\n\\hline\n");
        }
        sb.append("\\end{tabular}\n");
        return sb.toString();
    }

    private String spectralLinesLatexTable(List<EVNSpectralLine> lines) {
        StringBuilder sb = new StringBuilder();
        sb.append("\\begin{tabular}{|p{3cm}|p{3cm}|p{3cm}|p{3cm}|}\n")
                .append("\\hline\n")
                .append("\\rowcolor{gray!20}\n\\textbf{Rest frequency} & \\textbf{Shift} & \\textbf{Range} & \\textbf{Resolution} \\\\\n\\hline\n");
        for (EVNSpectralLine line : lines) {
            sb.append("\\rowcolor{white}\n")
                    .append(latexEsc(quantityString(line.getRestFrequency())))
                    .append(" & ").append(latexEsc(quantityString(line.getShift())))
                    .append(" & ").append(latexEsc(quantityString(line.getRange())))
                    .append(" & ").append(latexEsc(quantityString(line.getResolution())))
                    .append(" \\\\\n\\hline\n");
        }
        sb.append("\\end{tabular}\n");
        return sb.toString();
    }

    private String celestialTargetNames(List<Target> targets) {
        StringBuilder names = new StringBuilder();
        if (targets == null) {
            return names.toString();
        }
        for(Target target : targets) {
            if(target != null && target.getClass() == CelestialTarget.class) {
                if (names.length() > 0) names.append(", ");
                names.append(latexEsc(((CelestialTarget) target).getSourceName()));
            }
        }
        return names.toString();
    }

    private String timingWindowsLatex(List<ObservingConstraint> timings) {
        if(timings == null || timings.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("\\begin{tabular}{|p{4.5cm}|p{4.5cm}|p{1.5cm}|p{3.5cm}|}\n")
                .append("\\hline\n")
                .append("\\rowcolor{gray!20}\n\\textbf{Start} & \\textbf{End} & \\textbf{Exclude range} & \\textbf{Note} \\\\\n\\hline\n");
        for(ObservingConstraint constraint : timings) {
            if(constraint.getClass() == TimingWindow.class) {
                TimingWindow window = (TimingWindow) constraint;
                sb.append("\\rowcolor{white}\n")
                        .append(latexEsc(String.valueOf(window.getStartTime())))
                        .append(" & ").append(latexEsc(String.valueOf(window.getEndTime())))
                        .append(" & ").append(window.getIsAvoidConstraint() ? "Yes" : "No")
                        .append(" & ").append(window.getNote() != null ? latexEsc(window.getNote()) : "")
                        .append(" \\\\\n\\hline\n");
            }
        }
        sb.append("\\end{tabular}\n");
        return sb.toString();
    }

    private String planObsLatexCell(Observation obs) {
        if (obs.getRequestedResources() != null
                && obs.getRequestedResources().getPlanObsConfig() != null
                && !obs.getRequestedResources().getPlanObsConfig().isEmpty()) {
            return "\\href{https://planobs.jive.eu/"
                    + obs.getRequestedResources().getPlanObsConfig() + "}{link}";
        }
        return "";
    }

    private String observationsLatex(List<Observation> observations) {
        StringBuilder result = new StringBuilder();

        // separate observations by type
        List<Observation> targetObs = new ArrayList<>();
        List<Observation> calibObs = new ArrayList<>();
        for (Observation obs : observations) {
            if (obs instanceof VlbiObservation) {
                targetObs.add(obs);
            } else if (obs instanceof CalibrationObservation) {
                calibObs.add(obs);
            }
        }

        if (!targetObs.isEmpty()) {
            result.append(latexHeader("Target observations"));
            for (Observation obs : targetObs) {
                result.append(observationSubsection(obs));
            }
        }
        if (!calibObs.isEmpty()) {
            result.append(latexHeader("Calibration observations"));
            for (Observation obs : calibObs) {
                result.append(observationSubsection(obs));
            }
        }

        return result.toString();
    }

    /**
     * One subsubsection per observation: a field/value table of the observation's own
     * fields, then its technical goal in full (repeated if shared with other
     * observations), then a time-constraints table when present.
     */
    private String observationSubsection(Observation obs) {
        StringBuilder sb = new StringBuilder();
        String name = celestialTargetNames(Arrays.asList(obs.getTarget()));
        sb.append("\\subsubsection*{")
                .append(name.isEmpty() ? "observation " + obs.getId() : name)
                .append("}\n");

        Monitoring mon = obs.getMonitoring();
        String epochs = mon != null && mon.getNumberOfEpochs() != null
                ? String.valueOf(mon.getNumberOfEpochs()) : "";
        String cadence = mon != null ? latexEsc(mon.getCadenceDescription()) : "";
        String planObs = planObsLatexCell(obs);

        if (obs instanceof VlbiObservation vlbi) {
            List<Target> mpc = vlbi.getMultiPhaseCenter();
            sb.append(fieldValueTable(List.of(
                    new String[]{"Phase reference", celestialTargetNames(vlbi.getPhaseReference())},
                    new String[]{"Check sources", celestialTargetNames(vlbi.getCheckSource())},
                    new String[]{"\\#multi-phase centers",
                            mpc != null && !mpc.isEmpty() ? String.valueOf(mpc.size()) : ""},
                    new String[]{"\\#epochs", epochs},
                    new String[]{"Cadence", cadence},
                    new String[]{"PlanObs", planObs}
            )));
        } else if (obs instanceof CalibrationObservation calib) {
            // build intents string
            StringBuilder intents = new StringBuilder();
            if (calib.getIntents() != null) {
                for (CalibrationTarget_intendedUse intent : calib.getIntents()) {
                    if (intents.length() > 0) intents.append(", ");
                    intents.append(intent.value());
                }
            }
            sb.append(fieldValueTable(List.of(
                    new String[]{"Intents", latexEsc(intents.toString())},
                    new String[]{"\\#epochs", epochs},
                    new String[]{"Cadence", cadence},
                    new String[]{"PlanObs", planObs}
            )));
        }

        sb.append(technicalGoalDetailLatex(obs.getTechnicalGoal()));

        String timings = timingWindowsLatex(obs.getConstraints());
        if (!timings.isEmpty()) {
            sb.append(miniHeading("Time constraints")).append(timings);
        }
        return sb.toString();
    }

    /**
     * Writes "bibliography.tex" into the latex working directory: the bibliography commands
     * if the proposal has a .bib file, an empty comment otherwise, so that bibtex is not run
     * against a nonexistent "refs.bib".
     */
    private void writeBibliographyTex(Long proposalCode, boolean hasBibFile) throws IOException {
        String content = hasBibFile ?
                "\\bibliographystyle{polaris}\n{\\footnotesize\\bibliography{refs}}\n"
                : "% no bibliography file provided\n";
        proposalDocumentStore.writeStringToFile(content,
                proposalDocumentStore.getJustificationsPath(proposalCode) + "bibliography.tex");
    }

    /**
     * The PlanObs output of one observation: either the generated pdf file saved in the
     * latex working directory, or a label and error explaining why it could not be made.
     */
    private record PlanObsPdf(File file, String label, String error) {
    }

    /**
     * Writes "planObsSection.tex" into the latex working directory: one \\includepdf command
     * per PlanObs pdf produced by fetchPlanObsOutput, so they are appended to the end of the
     * summary pdf, plus a note for each observation whose PlanObs output could not be made.
     */
    private void writePlanObsSectionTex(ObservingProposal proposal) throws IOException {
        StringBuilder sb = new StringBuilder();
        List<PlanObsPdf> planObsOutput = fetchPlanObsOutput(proposal);
        if (!planObsOutput.isEmpty()) {
            sb.append("\\clearpage\n");
        }
        for (PlanObsPdf output : planObsOutput) {
            if (output.file() != null) {
                sb.append("\\clearpage\n\\includepdf[pages=-]{")
                        .append(output.file().getName()).append("}\n");
            } else {
                sb.append("\\paragraph{PlanObs output for '")
                        .append(latexEsc(output.label()))
                        .append("' could not be generated: ")
                        .append(latexEsc(output.error()))
                        .append("}\n\n");
            }
        }
        if (planObsOutput.isEmpty()) {
            sb.append("% no observation has a PlanObs configuration; nothing to append\n");
        }
        proposalDocumentStore.writeStringToFile(sb.toString(),
                proposalDocumentStore.getJustificationsPath(proposal.getId()) + "planObsSection.tex");
    }

    /**
     * Generate the PlanObs summary pdf of each observation of the proposal that has a
     * non-empty RequestedResources.planObsConfig, via the planobs_pdf.py script run by
     * PlanObsResource. Each pdf is saved into the latex working directory and appended to
     * the summary pdf by writePlanObsSectionTex. Failures do not abort the summary export:
     * a failure note is written into the document instead.
     * @param proposal the proposal whose observations are checked for planObsConfig
     * @return one PlanObsPdf per configured observation, in observation order
     */
    private List<PlanObsPdf> fetchPlanObsOutput(ObservingProposal proposal) {
        List<Observation> configured = new ArrayList<>();
        List<String> configs = new ArrayList<>();
        for (Observation obs : proposal.getObservations()) {
            String planObsConfig = obs.getRequestedResources() != null
                    ? obs.getRequestedResources().getPlanObsConfig() : null;
            if (planObsConfig != null && !planObsConfig.isBlank()) {
                configured.add(obs);
                configs.add(planObsConfig);
            }
        }

        List<PlanObsPdf> results = new ArrayList<>();
        if (configured.isEmpty()) {
            return results;
        }

        JsonNode scriptOutput;
        try {
            //getJustificationsPath is relative to the document store root; the script
            //runs in the service's working directory so it needs the absolute path
            File workingDir = proposalDocumentStore.fetchFile(
                    proposalDocumentStore.getJustificationsPath(proposal.getId()));
            scriptOutput = planObsResource.runPlanObsPdfScript(configs,
                    workingDir.getAbsolutePath());
        } catch (Exception e) {
            logger.warn("PlanObs pdf generation failed; "
                    + "the summary pdf will not contain PlanObs output", e);
            for (Observation obs : configured) {
                results.add(new PlanObsPdf(null, planObsLabel(obs),
                        "PlanObs pdf generation unavailable"));
            }
            return results;
        }

        Map<Integer, String> produced = new HashMap<>();
        for (JsonNode file : scriptOutput.path("files")) {
            produced.put(file.path("index").asInt(), file.path("file").asText());
        }
        Map<Integer, String> failures = new HashMap<>();
        String scriptError = null;
        for (JsonNode error : scriptOutput.path("errors")) {
            int index = error.path("index").asInt();
            //errors with an out-of-range index are script-level failures (e.g. a
            //missing output directory) rather than tied to one configuration
            if (index < 0 || index >= configured.size()) {
                scriptError = error.path("error").asText();
            } else {
                failures.put(index, error.path("error").asText());
            }
        }

        String justificationsPath = proposalDocumentStore.getJustificationsPath(proposal.getId());
        for (int i = 0; i < configured.size(); i++) {
            Observation obs = configured.get(i);
            String fileName = produced.get(i);
            if (fileName != null) {
                File pdf = proposalDocumentStore.fetchFile(justificationsPath + fileName);
                if (pdf.exists()) {
                    results.add(new PlanObsPdf(pdf, planObsLabel(obs), null));
                    continue;
                }
            }
            results.add(new PlanObsPdf(null, planObsLabel(obs),
                    failures.getOrDefault(i,
                            scriptError != null ? scriptError : "no pdf was produced")));
        }
        return results;
    }

    /** A human-readable label for an observation in PlanObs failure notes. */
    private String planObsLabel(Observation observation) {
        Target target = observation.getTarget();
        return target != null && target.getSourceName() != null
                ? target.getSourceName() : "observation " + observation.getId();
    }

    //********************** IMPORT ***************************
    @POST
    @Operation(summary="import a proposal")
    @Path("/import")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public ObservingProposal importProposal(ObservingProposal importProposal) {
        if(importProposal==null){
            throw new WebApplicationException("No file uploaded",400);
        }
        return persistImportedProposal(importProposal);
    }

    @POST
    @Operation(summary="import a proposal serialized in the standard upstream IVOA ProposalDM format")
    @Path("/import-std")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    @RolesAllowed("default-roles-orppst")
    public JsonNode importStandardProposal(JsonNode importProposal) {
        if(importProposal==null || importProposal.isNull()){
            throw new WebApplicationException("No file uploaded",400);
        }
        try {
            logger.info("import-std: transforming standard ProposalDM JSON");
            ObservingProposal imported = standardProposalMapper.fromStandardModel(importProposal);

            ObservingProposal newProposal;
            Person importer;
            synchronized (MODEL_CONTEXT_LOCK) {
                new ProposalManagementModel().createContext();
                newProposal = new ObservingProposal(imported);
                importer = resolveStdImportPersons(newProposal);
                newProposal.updateClonedReferences();
            }
            ObservingProposal result = finishImport(newProposal, imported.getTitle());
            notifyImportedInvestigators(result, importer);
            // serialize while the persistence context is still open: the proposal
            // contains managed Person entities whose referenced Organizations have
            // lazy collections - serializing after the transaction commits would
            // hit LazyInitializationException
            return ProposalManagementModel.jsonMapper().valueToTree(result);
        } catch (WebApplicationException wae) {
            if (wae.getResponse().getStatus() >= 500) {
                logger.error("import-std failed", wae);
            }
            throw wae;
        } catch (Throwable t) {
            logger.error("import-std failed", t);
            throw new WebApplicationException("import-std failed: " + t.getMessage(), 500);
        }
    }

    /**
     * Resolve investigators' persons against the database for a standard-model
     * import: persons are only looked up (matched on email), never created;
     * investigators without a matching person are dropped. The importing user
     * is always added to the proposal as a PI.
     * @return the importing user's Person
     */
    private Person resolveStdImportPersons(ObservingProposal newProposal) {
        HashMap<String, Person> existingPeopleMap = new HashMap<>();
        for (Person p : em.createQuery("SELECT p FROM Person p WHERE p.deleted = false", Person.class).getResultList()) {
            String email = p.getEMail();
            if (email != null && !email.trim().isEmpty()) {
                existingPeopleMap.put(email.trim().toLowerCase(Locale.ROOT), p);
            }
        }

        // getInvestigators() returns an unmodifiable list, so collect the
        // resolved investigators into a new list and set it back
        List<Investigator> investigators = new ArrayList<>();
        for (Investigator i : newProposal.getInvestigators()) {
            Person person = i.getPerson();
            String email = person == null ? null : person.getEMail();
            Person match = email == null ? null
                    : existingPeopleMap.get(email.trim().toLowerCase(Locale.ROOT));
            if (match != null) {
                i.setPerson(match);
                investigators.add(i);
            } else {
                logger.infof("import-std: dropping investigator '%s' (%s) - no matching person in database",
                        person == null ? "?" : person.getFullName(), email);
            }
        }
        newProposal.setInvestigators(investigators);

        // the importing user must always be on the proposal as a PI
        Person currentUser;
        try {
            currentUser = subjectMapResource.subjectMap(userInfo.getSubject()).getPerson();
        } catch (Exception e) {
            currentUser = null;
        }
        if (currentUser == null) {
            throw new WebApplicationException("importing user has no person record in this system", 400);
        }
        for (Investigator i : investigators) {
            if (i.getPerson().getId().equals(currentUser.getId())) {
                if (i.getType() != InvestigatorKind.PI) {
                    i.setType(InvestigatorKind.PI);
                }
                return currentUser;
            }
        }
        Investigator mine = new Investigator();
        mine.setPerson(currentUser);
        mine.setType(InvestigatorKind.PI);
        mine.setForPhD(false);
        boolean hasContactAuthor = investigators.stream().anyMatch(i -> i.getIsContactAuthor());
        mine.setIsContactAuthor(!hasContactAuthor);
        investigators.add(mine);
        logger.info("import-std: added importing user as PI");
        return currentUser;
    }

    /**
     * Send the 'added to proposal' notification to every imported investigator
     * other than the importing user, who performed the import themselves.
     * Failures are logged but do not fail the import.
     */
    private void notifyImportedInvestigators(ObservingProposal proposal, Person importer) {
        for (Investigator i : proposal.getInvestigators()) {
            if (i.getPerson().getId().equals(importer.getId())) {
                continue;
            }
            try {
                investigatorResource.notifyNewInvestigator(proposal, i);
            } catch (RuntimeException e) {
                logger.error("import-std: failed to notify investigator "
                        + i.getPerson().getFullName(), e);
            }
        }
    }

    private ObservingProposal persistImportedProposal(ObservingProposal importProposal) {
        ObservingProposal newProposal;
        synchronized (MODEL_CONTEXT_LOCK) {
            new ProposalManagementModel().createContext();
            newProposal = new ObservingProposal(importProposal);

            //List of existing organisations
            List<ObjectIdentifier> orgIds = organizationResource.getOrganizations();
            HashMap<String, Organization> existingOrganizationsMap = new HashMap<>();
            for (ObjectIdentifier oi: orgIds) {
                Organization organizationToAdd = organizationResource.getOrganization(oi.dbid);
                existingOrganizationsMap.put(organizationToAdd.getName(), organizationToAdd);
            }

            //List of existing people
            HashMap<String, Person> existingPeopleMap = new HashMap<>();
            for (Person personToAdd : em.createQuery("SELECT p FROM Person p WHERE p.deleted = false", Person.class).getResultList()) {
                String existingEmail = personToAdd.getEMail();
                if (existingEmail != null && !existingEmail.trim().isEmpty()) {
                    existingPeopleMap.put(existingEmail.trim().toLowerCase(Locale.ROOT), personToAdd);
                }
            }

            //Compare people and organisations to what's in the database only add new org is adding a new person
            List<Investigator> investigators = newProposal.getInvestigators();
            for (Investigator i : investigators) {
                Person person = i.getPerson();
                String importedEmail = person.getEMail();
                if (importedEmail == null || importedEmail.trim().isEmpty()) {
                    throw new WebApplicationException(
                            "Investigator '" + person.getFullName() + "' has no email address; email is required for import",
                            400);
                }
                String emailKey = importedEmail.trim().toLowerCase(Locale.ROOT);

                //If this person exists, use that record, else add them
                if(existingPeopleMap.containsKey(emailKey)) {
                    i.setPerson(existingPeopleMap.get(emailKey));
                } else {
                    //If organisation exists, use that record, else add it
                    Organization organization = person.getHomeInstitute();
                    if(existingOrganizationsMap.containsKey(organization.getName())) {
                        person.setHomeInstitute(existingOrganizationsMap.get(organization.getName()));
                    } else {
                        logger.info("Adding organisation " + organization.getName());
                        organization.setXmlId("0");
                        Organization newOrganization = organizationResource.createOrganization(organization);
                        person.setHomeInstitute(newOrganization);
                        existingOrganizationsMap.put(organization.getName(), newOrganization);
                    }
                    person.setXmlId("0");
                    i.setPerson(personResource.createPerson(person));
                    existingPeopleMap.put(emailKey, i.getPerson());
                }
            }

            //update references
            newProposal.updateClonedReferences();
        }

        return finishImport(newProposal, importProposal.getTitle());
    }

    /**
     * Persist the (cloned, person-resolved) imported proposal: persist, create
     * the document store, append '(import)' to the title and strip the imported
     * supporting document entries.
     */
    private ObservingProposal finishImport(ObservingProposal newProposal, String importedTitle) {
        //Persist the proposal
        em.persist(newProposal);
        //flush now so constraint violations surface inside the caller's
        //error handling rather than at transaction commit
        em.flush();

        //create the document store area for the new proposal
        try {
            proposalDocumentStore.createStorePaths(newProposal.getId());
        } catch (IOException e) {
            logger.error("import failed creating document store", e);
            throw new WebApplicationException(e);
        }

        //add '(import)' to the end of the imported proposal
        newProposal.setTitle(modifyProposalTitle(importedTitle, " (import)"));

        //Remove supporting document entries without deleting any files.
        List<ObjectIdentifier> oldDocuments = supportingDocumentResource.getSupportingDocuments(newProposal.getId(), null);
        for(ObjectIdentifier oldDocumentIdentifier : oldDocuments) {
            SupportingDocument supportingDocument = supportingDocumentResource.getSupportingDocument(newProposal.getId(), oldDocumentIdentifier.dbid);
            deleteChildObject(newProposal, supportingDocument,
                newProposal::removeFromSupportingDocuments);
        }

        //Import supporting documents separately.
        return newProposal;
    }

    //Other fields of an ObservingProposal have been split out into their own source file

    //Convenience functions --------------



}
