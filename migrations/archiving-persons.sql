alter table if exists "pdm"."Person" add column "deleted" boolean not null default false;
alter table if exists "pdm"."Person" alter column "deleted" drop default;

create table "pdm"."ArchivedPerson" ("ID" bigint not null, "address" varchar(255) not null, "fullName" varchar(255) not null, "currentPerson" bigint not null, "SUBMITTEDPROPOSAL_ID" bigint, primary key ("ID"));
alter table if exists "pdm"."ArchivedPerson" add constraint "FK85phyee27ij4g9kcl1gsjb427" foreign key ("currentPerson") references "pdm"."Person";
alter table if exists "pdm"."ArchivedPerson" add constraint "FKtfc3slr4lq12f1o3f7yynhjs9" foreign key ("SUBMITTEDPROPOSAL_ID") references "pdm"."SubmittedProposal";
create sequence "ArchivedPerson_SEQ" start with 1 increment by 50;

insert into "pdm"."Organization" ("ID", "Organization_SUBTYPE", address, name) values (0, 'proposal:Organization', 'nowhere', 'deleted reference');