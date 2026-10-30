package org.orph2020.pst.apiimpl.rest;

import io.quarkus.logging.Log;
import io.quarkus.mailer.MailTemplate;
import io.quarkus.qute.CheckedTemplate;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.ivoa.dm.proposal.prop.Investigator;
import org.ivoa.dm.proposal.prop.InvestigatorKind;
import org.ivoa.dm.proposal.prop.ObservingProposal;
import org.ivoa.dm.proposal.prop.Person;
import org.jboss.resteasy.reactive.RestQuery;
import org.orph2020.pst.apiimpl.CurrentUserChecks;
import org.orph2020.pst.common.json.InvestigatorMailData;
import org.orph2020.pst.common.json.ObjectIdentifier;

import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;

@Path("proposals/{proposalCode}/investigators")
@Tag(name = "proposals-investigators")
@Produces(MediaType.APPLICATION_JSON)
@ApplicationScoped
@RolesAllowed("default-roles-orppst")
public class InvestigatorResource extends ObjectResourceBase {
    @Inject
    CurrentUserChecks currentUserChecks;

    @Inject
    SubjectMapResource subjectMapResource;

    @Inject
    JsonWebToken userInfo;

    @CheckedTemplate
    static class Templates {
        public static native
        MailTemplate.MailTemplateInstance
        addedToProposal(InvestigatorMailData data);

        public static native
        MailTemplate.MailTemplateInstance
        removedFromProposal(InvestigatorMailData data);
    }

    private Investigator findInvestigatorFromList(List<Investigator> investigators, long id) {
        return investigators
                .stream().filter(o -> Long.valueOf(id).equals(o.getId())).findAny().orElse(null);
    }

    private Investigator findInvestigatorByQuery(long proposalCode, long id) {
        TypedQuery<Investigator> q = em.createQuery(
                "Select i From ObservingProposal p join p.investigators i where p._id = :pid and  i._id = :iid",
                Investigator.class
        );
        q.setParameter("pid", proposalCode);
        q.setParameter("iid", id);
        return q.getSingleResult();
    }

    @GET
    @Operation(summary = "get the list of ObjectIdentifiers for the Investigators associated with the given ObservingProposal, optionally provide a name as a query to get that particular Investigator's identifier")
    public List<ObjectIdentifier> getInvestigators(@PathParam("proposalCode") Long proposalCode,
                                                   @RestQuery String fullName)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        if (fullName == null) {
            return getObjectIdentifiers(
                    "Select i._id,p.fullName From ObservingProposal o Inner join o.investigators i Inner join i.person p where o._id = ?1 ORDER BY p.fullName",
                    proposalCode
            );
        } else {
            return getObjectIdentifiers(
                    "Select i._id,p.fullName From ObservingProposal o Inner join o.investigators i Inner join i.person p where o._id = ?1 and p.fullName like ?2 ORDER BY p.fullName",
                    proposalCode, fullName
            );
        }
    }

    @GET
    @Path("/asObjects")
    @Operation(summary = "get a list of Investigators for a given ObservingProposal, returns a list of investigator objects")
    public List<Investigator> getInvestigatorsAsObjects(@PathParam("proposalCode") Long proposalCode) {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        TypedQuery<Investigator> q = em.createQuery(
                "Select i from ObservingProposal p join p.investigators i where p._id = :pid order by i._id",
                Investigator.class);
        q.setParameter("pid", proposalCode);
        return q.getResultList();
    }


    @GET
    @Path("/{investigatorId}")
    @Operation(summary = "get the Investigator specified by the 'id' associated with the given ObservingProposal")
    public Investigator getInvestigator(@PathParam("proposalCode") Long proposalCode,
                                        @PathParam("investigatorId") Long id)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        return findInvestigatorByQuery(proposalCode, id);
    }


    @POST
    @Operation(summary = "add a new Investigator, using an existing Person, to the ObservationProposal specified")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Investigator addPersonAsInvestigator(@PathParam("proposalCode") long proposalCode,
                                            Investigator investigator)
            throws WebApplicationException
    {
        ObservingProposal proposal = findObject(ObservingProposal.class, proposalCode);
        if (investigator.getType() == InvestigatorKind.PI) {
            currentUserChecks.assertCurrentUserIsPi(proposalCode);
        } else {
            currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        }
        Investigator newInvestigator = addNewChildObject(proposal, investigator, proposal::addToInvestigators);
        try {
            notifyNewInvestigator(proposal, investigator);
        } catch (RuntimeException e) {
            // a failure to send the notification email must not undo adding the investigator
            Log.error("new investigator mail failed", e);
        }
        return newInvestigator;
    }

    private void notifyNewInvestigator(ObservingProposal proposal, Investigator investigator) {
        Person person = findObject(Person.class, investigator.getPerson().getId());
        String email = person.getEMail();
        if (email.isBlank()) {
            Log.warn("no email address for investigator " + person.getFullName() + " - notification not sent");
            return;
        }

        Person inviter = subjectMapResource.subjectMap(userInfo.getSubject()).getPerson();

        InvestigatorMailData mailData =
                new InvestigatorMailData(proposal, person, investigator.getType(), inviter.getFullName());

        Uni<Void> mail = Templates.addedToProposal(mailData)
                .to(email)
                .subject("You have been added to proposal '" + proposal.getTitle() + "'")
                .send();

        mail.subscribe().with(
                item -> Log.info("new investigator mail sent"),
                error -> Log.error("new investigator mail failed", error)
        );
    }

    @DELETE
    @Path("/{investigatorId}")
    @Operation(summary = "remove the Investigator specified by 'id' from the ObservingProposal identified by 'proposalCode'")
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response removeInvestigator(@PathParam("proposalCode") Long proposalCode,
                                       @PathParam("investigatorId") Long id)
            throws WebApplicationException
    {
        ObservingProposal observingProposal = findObject(ObservingProposal.class, proposalCode);
        currentUserChecks.assertCurrentUserIsPi(proposalCode);

        Investigator investigator = findInvestigatorFromList(observingProposal.getInvestigators(), id);

        if (investigator == null) {
            throw new WebApplicationException(
                    String.format(NON_ASSOCIATE_ID, "Investigator", id, "ObservingProposal", proposalCode),
                    422
            );
        }

        observingProposal.removeFromInvestigators(investigator);
        try {
            notifyRemovedInvestigator(observingProposal, investigator);
        } catch (RuntimeException e) {
            // a failure to send the notification email must not undo removing the investigator
            Log.error("removed investigator mail failed", e);
        }

        return emptyResponse204();
    }

    private void notifyRemovedInvestigator(ObservingProposal proposal, Investigator investigator) {
        Person person = findObject(Person.class, investigator.getPerson().getId());
        String email = person.getEMail();
        if (email.isBlank()) {
            Log.warn("no email address for investigator " + person.getFullName() + " - notification not sent");
            return;
        }

        Person remover = subjectMapResource.subjectMap(userInfo.getSubject()).getPerson();

        InvestigatorMailData mailData =
                new InvestigatorMailData(proposal, person, investigator.getType(), remover.getFullName());

        Uni<Void> mail = Templates.removedFromProposal(mailData)
                .to(email)
                .subject("You have been removed from proposal '" + proposal.getTitle() + "'")
                .send();

        mail.subscribe().with(
                item -> Log.info("removed investigator mail sent"),
                error -> Log.error("removed investigator mail failed", error)
        );
    }


    @PUT
    @Path("/{investigatorId}/kind")
    @Operation(summary = "change the 'kind' ('PI' or 'COI') of the Investigator specified by the 'id'")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response changeInvestigatorKind(@PathParam("proposalCode") Long proposalCode,
                                           @PathParam("investigatorId") Long id,
                                           InvestigatorKind replacementKind)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsPi(proposalCode);
        Investigator investigator = findInvestigatorByQuery(proposalCode, id);
        investigator.setType(replacementKind);
        return responseWrapper(investigator, 201);
    }

    @PUT
    @Path("/{investigatorId}/forPhD")
    @Operation(summary = "change the 'forPhD' status of the Investigator specified by the 'id'")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response changeInvestigatorForPhD(@PathParam("proposalCode") Long proposalCode,
                                             @PathParam("investigatorId") Long id,
                                             Boolean replacementForPhD)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsInvestigator(proposalCode);
        Investigator investigator = findInvestigatorByQuery(proposalCode, id);
        investigator.setForPhD(replacementForPhD);

        return responseWrapper(investigator, 201);
    }

    @PUT
    @Path("/{investigatorId}/contactAuthor/{replacementContactAuthor}")
    @Operation(summary = "change the 'contactAuthor' status of the Investigator specified by the 'id'")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional(rollbackOn = {WebApplicationException.class})
    public Response changeInvestigatorContactAuthor(@PathParam("proposalCode") Long proposalCode,
                                                    @PathParam("investigatorId") Long id,
                                                    // using a PathParam for this bool to work around a bug in the code generator that doesn't send a body when the content is 'falsy'
                                                    // we're using 2.0.2 of openapi-codegen, should at some point try to upgrade this and other versions
                                                    @PathParam("replacementContactAuthor") Boolean replacementContactAuthor)
            throws WebApplicationException
    {
        currentUserChecks.assertCurrentUserIsPi(proposalCode);
        Investigator investigator = findInvestigatorByQuery(proposalCode, id);
        investigator.setIsContactAuthor(replacementContactAuthor);

        return responseWrapper(investigator, 201);
    }
}
