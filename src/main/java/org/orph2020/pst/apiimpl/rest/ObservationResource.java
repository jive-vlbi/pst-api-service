package org.orph2020.pst.apiimpl.rest;

import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.ivoa.dm.proposal.prop.*;
import org.jboss.resteasy.reactive.ResponseStatus;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestQuery;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import org.orph2020.pst.common.json.ObjectIdentifier;
import org.orph2020.pst.apiimpl.CurrentUserChecks;

import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

@Path("proposals/{proposalCode}/observations")
@Tag(name = "proposals-observations")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("default-roles-orppst")
public class ObservationResource extends ObjectResourceBase {
    @Inject
    CurrentUserChecks currentUserChecks;

    private Observation findObservation(List<Observation> observations, Long id, Long proposalCode)
            throws WebApplicationException
    {
        return observations.stream().filter(o -> id.equals(o.getId())).findAny()
                .orElseThrow(() -> new WebApplicationException(
                        String.format(NON_ASSOCIATE_ID, "Observation", id, "ObservingProposal", proposalCode)
                ));
    }


    enum ObsType {
        TargetObservation,
        CalibrationObservation,
        VlbiObservation
    }
    @GET
    @Operation(summary = "get the list of ObjectIdentifiers for the Observations associated with the given ObservingProposal, optionally provide a srcName as a query to get that particular Observation's identifier")
    public List<ObjectIdentifier> getObservations(@PathParam("proposalCode") Long proposalCode,
                                                  @RestQuery String srcName,
                                                  @RestQuery ObsType type)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        String select = type == ObsType.CalibrationObservation ?
                "select o._id,concat(cast(Type(o) as string), ':',o.intents),t.sourceName " :
                "select o._id,cast(Type(o) as string),t.sourceName ";
        String from = "from ObservingProposal p ";
        String innerJoin = "inner join p.observations o inner join o.target t ";
        String where = "where p._id = ?1 ";
        String orderBy = "order by t.sourceName";

        List<Object> params = new ArrayList<>();
        params.add(proposalCode);
        int paramIndex = 1;

        String typeQuery = "";
        if (type != null) {
            typeQuery = "and cast(Type(o) as string) like ?" + (++paramIndex) + " ";
        }
        String srcLike = "";
        if (srcName != null) {
            srcLike = "and t.sourceName like ?" + (++paramIndex) + " ";
        }

        String qlString = select + from + innerJoin + where +
                typeQuery + srcLike + orderBy;

        if (type != null) params.add("%" + type.name() + "%");
        if (srcName != null) params.add(srcName);

        List<ObjectIdentifier> result = getObjectIdentifiersAlt(qlString, params.toArray());

        // edit the 'type' name i.e., the ObjectIdentifier.code member, to use as a display string
        // general format: 'proposal:<Type>Observation'
        // query ObsType='CalibrationObservation' format: 'proposal:CalibrationObservation:<INTENTS>'
        // we want '<Type>' in general, and 'Calibration (<intents>)' for the specified query

        if (type == ObsType.CalibrationObservation) {
            //specific query case
            for (ObjectIdentifier oi : result) {
                oi.code = "Calibration (" +
                        oi.code
                                .substring(oi.code.lastIndexOf(":") + 1)
                                .toLowerCase()
                        + ")";
            }
        } else {
            //general case
            for (ObjectIdentifier oi : result) {
                if (oi.code.contains("TargetObservation")) {
                    oi.code = "Target";
                } else if (oi.code.contains("CalibrationObservation")) {
                    oi.code = "Calibration";
                } else if (oi.code.contains("VlbiObservation")) {
                    oi.code = "VLBI";
                }
                //else nothing - 'code' remains as is from the query
            }
        }

        return result;
    }

    @GET
    @Path("/{observationId}")
    @Operation(summary = "get the Observation specified by the DB id belonging to the given proposal")
    public Observation getObservation(@PathParam("proposalCode") Long proposalCode,
                                      @PathParam("observationId") Long observationId)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        return findChildByQuery(ObservingProposal.class, Observation.class, "observations",
                proposalCode, observationId);
    }

    private void CheckTimingWindow(TimingWindow timingWindow) throws WebApplicationException
    {
        if(timingWindow.getStartTime().getTime() > timingWindow.getEndTime().getTime()) {
            throw new WebApplicationException("Start time cannot be after end time");
        }
    }

    @POST
    @Operation(summary = "add a new Observation to the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @ResponseStatus(201)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Observation addNewObservation(@PathParam("proposalCode") Long proposalCode,
                                         Observation observation)
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        for(ObservingConstraint constraint : observation.getConstraints()) {
            if(constraint.getClass() == TimingWindow.class) {
                CheckTimingWindow((TimingWindow) constraint);
            }
        }

        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        Observation clonedObservation;
        synchronized (MODEL_CONTEXT_LOCK) {
            new ProposalModel().createContext();
            // Notice the use of 'copyMe' to clone any input observation in case it has been cloned
            // in the GUI and has any database Ids in it. Also note that if Observation were not
            // abstract then copy constructor would be the correct thing to do.
            clonedObservation = observation.copyMe();
        }
        return addNewChildObject(observingProposal, clonedObservation,
              observingProposal::addToObservations);
    }


    @DELETE
    @Path("/{observationId}")
    @Operation(summary = "remove the Observation specified by 'observationId' from the given ObservingProposal")
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response removeObservation(@PathParam("proposalCode") Long proposalCode,
                                      @PathParam("observationId") Long id)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        Observation observation =
                findObservation(observingProposal.getObservations(), id, proposalCode);
        return deleteChildObject(observingProposal,observation,
                observingProposal::removeFromObservations);
    }

    @PUT
    @Path("/{observationId}/target")
    @Operation(summary = "replace the Target of the Observation for the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replaceTarget(@PathParam("proposalCode") Long proposalCode,
                                  @PathParam("observationId") Long observationId,
                                  Target target)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);


        //TODO: Check if target is real and belongs to this proposal?
        observation.setTarget(target);

        //observation.getTarget().replaceAll(t -> {if(t.getId() == target.getId()) return target; else return t;});//IMPL it would be nice if generated code had replace in list.

        return responseWrapper(observation, 201);
    }

    @PUT
    @Path("/{observationId}/field")
    @Operation(summary = "replace the Field of the given Observation for the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replaceField(@PathParam("proposalCode") Long proposalCode,
                                 @PathParam("observationId") Long observationId,
                                 Field field)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);

        observation.setField(field);

        return responseWrapper(observation, 201);
    }

    @PUT
    @Path("/{observationId}/technicalGoal")
    @Operation(summary = "replace the TechnicalGoal of the given Observation for the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replaceTechnicalGoal(@PathParam("proposalCode") Long proposalCode,
                                         @PathParam("observationId") Long observationId,
                                         TechnicalGoal technicalGoal)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        Observation observation =
                findObservation(observingProposal.getObservations(), observationId, proposalCode);
        observation.setTechnicalGoal(technicalGoal);

        return responseWrapper(observation, 201);
    }

    @PUT
    @Path("/{observationId}/resources")
    @Operation(summary = "replace the RequestedResources of the given Observation for the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replaceRequestedResources(@PathParam("proposalCode") Long proposalCode,
                                             @PathParam("observationId") Long observationId,
                                             RequestedResources requestedResources)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        Observation observation =
                findObservation(observingProposal.getObservations(), observationId, proposalCode);
        observation.setRequestedResources(requestedResources);

        return responseWrapper(observation, 201);
    }

    @PUT
    @Path("{observationId}/calibrationIntendedUse")
    @Operation(summary = "replace the IntendedUse of the given CalibrationObservation")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replaceIntendedUse(@PathParam("proposalCode") Long proposalCode,
                                       @PathParam("observationId") Long observationId,
                                       List<CalibrationTarget_intendedUse> replacementUse)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Observation observingProposal = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);

        if (observingProposal instanceof CalibrationObservation) {
            ((CalibrationObservation) observingProposal).setIntents(replacementUse);
        } else {
            throw new WebApplicationException(
                    String.format("Observation with id %d is NOT a CalibrationObservation", observationId)
            );
        }

        return responseWrapper(observingProposal, 201);
    }

    @PUT
    @Path("{observationId}/phaseReference")
    @Operation(summary = "replace the phase reference sources of the given VlbiObservation")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replacePhaseReference(@PathParam("proposalCode") Long proposalCode,
                                          @PathParam("observationId") Long observationId,
                                          List<Target> phaseReference)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);

        if (observation instanceof VlbiObservation) {
            ((VlbiObservation) observation).setPhaseReference(phaseReference);
        } else {
            throw new WebApplicationException(
                    String.format("Observation with id %d is NOT a VlbiObservation", observationId)
            );
        }

        return responseWrapper(observation, 201);
    }

    @PUT
    @Path("{observationId}/checkSource")
    @Operation(summary = "replace the check sources of the given VlbiObservation")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response replaceCheckSource(@PathParam("proposalCode") Long proposalCode,
                                       @PathParam("observationId") Long observationId,
                                       List<Target> checkSource)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);

        if (observation instanceof VlbiObservation) {
            ((VlbiObservation) observation).setCheckSource(checkSource);
        } else {
            throw new WebApplicationException(
                    String.format("Observation with id %d is NOT a VlbiObservation", observationId)
            );
        }

        return responseWrapper(observation, 201);
    }



    @GET
    @Path("/{observationId}/constraints")
    @Operation(summary = "get the list of Constraints for the given Observation in the given ObservingProposal")
    public List<ObservingConstraint> getConstraints(@PathParam("proposalCode") Long proposalCode,
                                           @PathParam("observationId") Long observationId)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);
        return observation.getConstraints();
    }

    @GET
    @Path("/{observationId}/constraints/{constraintId}")
    @Operation(summary = "get the constraint referenced by the 'constraintId' for the given observation")
    public ObservingConstraint getConstraint(
            @PathParam("proposalCode")  Long proposalCode,
            @PathParam("observationId") Long observationId,
            @PathParam("constraintId") Long constraintId)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(observationId);
        return findChildByQuery(Observation.class, ObservingConstraint.class,
                "constraints", observationId, constraintId);
    }

    @POST
    @Path("/{observationId}/constraints")
    @Operation(summary = "add a new Constraint to the Observation specified by 'id' in the given ObservingProposal")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public ObservingConstraint addNewConstraint(@PathParam("proposalCode") Long proposalCode,
                                       @PathParam("observationId") Long id,
                                                ObservingConstraint constraint)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        if(constraint.getClass() == TimingWindow.class) {
            CheckTimingWindow((TimingWindow) constraint);
         }

        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        Observation observation =
                findObservation(observingProposal.getObservations(), id, proposalCode);
        // apparently need to manually lock when adding or removing rows with an _ORDER column
        em.lock(observation, LockModeType.PESSIMISTIC_WRITE);

        return addNewChildObject(observation, constraint, observation::addToConstraints);
    }

    @DELETE
    @Path("/{observationId}/constraints/{constraintId}")
    @Operation(summary = "remove the specified Constraint from the Observation of the given ObservationProposal")
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response removeConstraint(@PathParam("proposalCode") Long proposalCode,
                                     @PathParam("observationId") Long observationId,
                                     @PathParam("constraintId") Long constraintId)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        Observation observation =
                findObservation(observingProposal.getObservations(), observationId, proposalCode);
        List<ObservingConstraint> constraints = observation.getConstraints();

        ObservingConstraint constraint = constraints
                .stream().filter(o -> constraintId.equals(o.getId())).findAny()
                .orElseThrow(() -> new WebApplicationException(
                        String.format(NON_ASSOCIATE_ID, "Constraint", constraintId,
                                "Observation", observationId)
                ));

        // apparently need to manually lock when adding or removing rows with an _ORDER column
        em.lock(observation, LockModeType.PESSIMISTIC_WRITE);
        return deleteChildObject(observation, constraint, observation::removeFromConstraints);
    }

    @PUT
    @Path("/{observationId}/timingWindows/{timingWindowId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "replaces the timing window referenced by 'timingWindowId' for the given observation")
    @Transactional(rollbackOn = {WebApplicationException.class})
    public TimingWindow replaceTimingWindow(
            @PathParam("proposalCode") Long proposalCode,
            @PathParam("observationId") Long observationId,
            @PathParam("timingWindowId") Long timingWindowId,
            TimingWindow replacementWindow
    )
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        CheckTimingWindow(replacementWindow);

        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);

        TimingWindow window = findChildByQuery(Observation.class, TimingWindow.class,
                "constraints", observationId, timingWindowId);

        //WORK-AROUND: changes to 'isAvoidConstraint' and/or 'note' fields only won't update the window,
        //so we nudge the 'endTime' (or could use startTime) by a millisecond to get the window to update
        if (window.getStartTime().getTime() == replacementWindow.getStartTime().getTime() &&
                window.getEndTime().getTime() == replacementWindow.getEndTime().getTime())
        {
            Date d = new Date();

            //randomise the sign of the nudge such that the long term mean is zero
            long nudge = d.getTime() % 2 == 0 ? 1L : -1L;

            replacementWindow.setEndTime(new Date(replacementWindow.getEndTime().getTime() + nudge));
        }

        window.updateUsing(replacementWindow);

        em.merge(window);

        return window;
    }

    @PUT
    @Path("/{observationId}/monitoring")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "replaces the monitoring for the given observation")
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Monitoring replaceMonitoring(
            @PathParam("proposalCode") Long proposalCode,
            @PathParam("observationId") Long observationId,
            Monitoring replacementMonitoring
    )
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);

        Observation observation = findChildByQuery(ObservingProposal.class, Observation.class,
                "observations", proposalCode, observationId);

        Monitoring monitoring = observation.getMonitoring();
        if (monitoring == null) {
            monitoring = new Monitoring();
            observation.setMonitoring(monitoring);
        }

        monitoring.updateUsing(replacementMonitoring);

        em.merge(monitoring);

        return monitoring;
    }

    @POST
    @Path("/{observationId}/uploadMultiPhaseCenters")
    @Operation(summary = "upload a list of targets contained in a file as phase centers for this observation")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response uploadMultiPhaseCenters(@PathParam("proposalCode") Long proposalCode,
                                            @PathParam("observationId") Long observationId,
                                            @RestForm("document") @Schema(implementation = TargetListFileReader.UploadTargetList.class)
                                            FileUpload fileUpload)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);

        List<Target> targetList = TargetListFileReader.getTargetListFromUpload(em, new ArrayList<>(), fileUpload);

        if (!fileUpload.uploadedFile().toFile().delete())
        {
            throw new WebApplicationException("unable to delete uploaded file: " + fileUpload.fileName(), 400);
        }

        VlbiObservation observation = findChildByQuery(ObservingProposal.class, VlbiObservation.class,
                "observations", proposalCode, observationId);
        observation.setMultiPhaseCenter(targetList);

        return responseWrapper(observation.getMultiPhaseCenter(), 200);
    }
    
    @DELETE
    @Path("/{observationId}/multiPhaseCenters")
    @Operation(summary = "clear the list of phase centers for this observation")
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response deleteMultiPhaseCenters(@PathParam("proposalCode") Long proposalCode,
                                            @PathParam("observationId") Long observationId)
        throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        VlbiObservation observation = findChildByQuery(ObservingProposal.class, VlbiObservation.class,
                "observations", proposalCode, observationId);
        observation.setMultiPhaseCenter(new ArrayList<>());

        return emptyResponse204();
    }

}
