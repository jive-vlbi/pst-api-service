package org.orph2020.pst.apiimpl.rest;
/*
 * Created on 16/03/2023 by Paul Harrison (paul.harrison@manchester.ac.uk).
 */

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.TypedQuery;
import jakarta.inject.Inject;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.ivoa.dm.proposal.management.Reviewer;
import org.ivoa.dm.proposal.prop.Organization;
import org.ivoa.dm.proposal.management.TAC;
import org.ivoa.dm.proposal.management.CommitteeMember;
import org.ivoa.dm.proposal.prop.Person;
import org.ivoa.dm.proposal.prop.ObservingProposal;
import org.ivoa.dm.proposal.prop.Investigator;
import org.ivoa.dm.ivoa.StringIdentifier ;
import org.jboss.resteasy.reactive.RestQuery;
import org.orph2020.pst.apiimpl.entities.SubjectMap;
import org.orph2020.pst.common.json.ObjectIdentifier;
import org.orph2020.pst.apiimpl.CurrentUserChecks;

import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;


@Produces(MediaType.APPLICATION_JSON)
@Path("people")
@Tag(name = "people")
@ApplicationScoped
// post is part of the registration process, can't require a role there
public class PersonResource extends ObjectResourceBase {
   @Inject
   SubjectMapResource subjectMapResource;

   @Inject
   CurrentUserChecks currentUserChecks;

   private void checkEmail(String incomingEmail) {
      String qlString = "select p.eMail from Person p";
      TypedQuery<String> query = em.createQuery(qlString, String.class);

      List<String> emails = query.getResultList();
      //check for an existing duplicate email address
      if (emails.stream().anyMatch(email -> email.equals(incomingEmail))) {
         // the incoming email must be unique
         throw new WebApplicationException(
                 String.format("email: '%s' is already in use", incomingEmail),
                 Response.Status.BAD_REQUEST);
      }
   }

   @GET
   @Operation(summary = "get People from the database, optionally provide a name to find all the people with that name")
   @RolesAllowed("default-roles-orppst")
   public List<ObjectIdentifier> getPeople(@RestQuery String name) {
      if(name == null)
         return getObjectIdentifiers("SELECT o._id,o.fullName FROM Person o ORDER BY o.fullName");
      else
         return getObjectIdentifiers("SELECT o._id,o.fullName FROM Person o Where o.fullName like ?1 ORDER BY o.fullName", name);
   }

   @GET
   @Path("notReviewers")
   @Operation(summary = "get a list of all the People who are not Reviewers")
   @RolesAllowed({"tac_admin"})
   public List<Person> getNotReviewers() {

       TypedQuery<Person> queryPeople =
               em.createQuery("select p from Person p", Person.class);

       List<Person> people = queryPeople.getResultList();

       TypedQuery<Reviewer> queryReviewers =
               em.createQuery("select r from Reviewer r", Reviewer.class);

       List<Reviewer> reviewers = queryReviewers.getResultList();

       //filter on DB id for people
       Set<Long> reviewerIDs = reviewers
               .stream()
               .map(reviewer -> reviewer.getPerson().getId())
               .collect(Collectors.toSet());

       return people
               .stream()
               .filter(person -> !reviewerIDs.contains(person.getId()))
               .collect(Collectors.toList());
   }

   @GET
   @Path("email")
   @RolesAllowed("default-roles-orppst")
   @Operation(summary = "get the Person with the provided email address, no match returns a 404 error")
   public Person getPersonByEmail(@RestQuery String email)
   {
       List<Person> people = em.createQuery(
               "SELECT p FROM Person p WHERE lower(p.eMail) = lower(?1) AND p.deleted = false",
               Person.class)
               .setParameter(1, email)
               .getResultList();
       if (people.isEmpty()) {
           //the entity must be JSON so that the client can read the status code
           throw new WebApplicationException(Response
                   .status(Response.Status.NOT_FOUND)
                   .entity(Map.of("statusCode", 404,
                           "message", "no person found with email: " + email))
                   .build());
       }
       return people.get(0);
   }

   @GET
   @Path("{id}")
   @Operation(summary = "get the specified Person")
   @RolesAllowed("default-roles-orppst")
   public Person getPerson(@PathParam("id") Long id) {
      return findObject(Person.class, id);
   }

   @POST
   @Operation(summary = "create a new Person in the database")
   @Consumes(MediaType.APPLICATION_JSON)
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Person createPerson(Person person)
           throws WebApplicationException
   {
      person.setDeleted(false);
      //throws if email non-unique
      checkEmail(person.getEMail());

      return persistObject(person);
   }

   @POST
   @Path("{keycloakUid}")
   @Operation(summary = "create a new Person in the database from a keycloak 'user'")
   @Consumes(MediaType.APPLICATION_JSON)
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Person createPersonFromKeycloak(@PathParam("keycloakUid") String kcUid, Person person)
   {
      person.setDeleted(false);
      Person result = persistObject(person);

      //store the user's keycloak UID
      em.persist(new SubjectMap(person, kcUid));

      return result;
   }

   @DELETE
   @Path("{id}")
   @RolesAllowed("default-roles-orppst")
   @Operation(summary = "delete the Person specified by the 'id' from the database")
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Response deletePerson(@PathParam("id") Long id)
           throws WebApplicationException
   {
      currentUserChecks.assertCurrentUserIsPerson(id);
      // First at least have to remove the SubjectMap entry,
      SubjectMap subjectMap = subjectMapResource.findSubjectMap(id);
      removeObject(SubjectMap.class, subjectMap._id);

      Person person = findObject(Person.class, id);
      person.setFullName("ACCOUNT DELETED");
      person.setEMail("");
      // 0 is the ID of the "deleted" organization
      person.setHomeInstitute(findObject(Organization.class, 0L));
      person.setOrcidId(new StringIdentifier(""));
      person.setDeleted(true);

      // remove this person as Investigator from all ObservingProposals
      List<ObservingProposal> observingProposals = em.createQuery("SELECT DISTINCT op FROM ObservingProposal op JOIN op.investigators i WHERE i.person.id = :personId", ObservingProposal.class)
          .setParameter("personId", id)
          .getResultList();
      for (ObservingProposal observingProposal : observingProposals) {
          // toList() materializes the matches so removing from the live collection is safe
          observingProposal.getInvestigators().stream()
              .filter(investigator -> investigator.getPerson().getId().equals(id))
              .toList()
              .forEach(observingProposal::removeFromInvestigators);
      }
      
      // remove this person as CommitteeMember from all TACs
      List<TAC> tacs = em.createQuery("SELECT DISTINCT t FROM TAC t JOIN t.members m WHERE m.member.person.id = :personId", TAC.class)
          .setParameter("personId", id)
          .getResultList();
      for (TAC tac : tacs) {
          tac.getMembers().stream()
              .filter(member -> member.getMember().getPerson().getId().equals(id))
              .toList()
              .forEach(tac::removeFromMembers);
      }

      return emptyResponse204();
   }

   @PUT
   @Operation(summary = "update a Person's full name")
   @Consumes(MediaType.TEXT_PLAIN)
   @Path("{id}/fullName")
   @RolesAllowed("default-roles-orppst")
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Response updateFullName(@PathParam("id") Long personId, String replacementFullName)
      throws WebApplicationException
   {
      currentUserChecks.assertCurrentUserIsPerson(personId);
      Person person = findObject(Person.class, personId);

      person.setFullName(replacementFullName);

      return responseWrapper(person, 201);
   }

   @PUT
   @Operation(summary = "update a Person's email address")
   @Consumes(MediaType.TEXT_PLAIN)
   @Path("{id}/eMail")
   @RolesAllowed("default-roles-orppst")
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Response updateEMail(@PathParam("id") Long personId, String replacementEMail)
           throws WebApplicationException
   {
      currentUserChecks.assertCurrentUserIsPerson(personId);
      //throws if email not unique
      checkEmail(replacementEMail);

      Person person = findObject(Person.class, personId);

      person.setEMail(replacementEMail);

      return responseWrapper(person, 201);
   }

   @PUT
   @Operation(summary = "update a Person's orcid ID")
   @Consumes(MediaType.TEXT_PLAIN)
   @Path("{id}/orcidId")
   @RolesAllowed("default-roles-orppst")
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Response updateOrcidId(@PathParam("id") Long personId, String replacementOrcidId)
           throws WebApplicationException
   {
      currentUserChecks.assertCurrentUserIsPerson(personId);
      Person person = findObject(Person.class, personId);

      person.setOrcidId(new StringIdentifier(replacementOrcidId));

      return responseWrapper(person, 201);
   }

   @PUT
   @Operation(summary = "update a Person's home institute")
   @Path("{id}/homeInstitute")
   @Consumes(MediaType.APPLICATION_JSON)
   @RolesAllowed("default-roles-orppst")
   @Transactional(rollbackOn = {WebApplicationException.class})
   public Response updateHomeInstitute(@PathParam("id") Long personId, Organization replacementHomeInstitute)
      throws WebApplicationException
   {
      currentUserChecks.assertCurrentUserIsPerson(personId);
      Person person = findObject(Person.class, personId);

      person.setHomeInstitute(replacementHomeInstitute);

      return responseWrapper(person, 201);
   }

}
