alter table if exists "pdm"."EVNSpectralLine" add column "channelSensitivity_value" float(53) not null default 0;
alter table if exists "pdm"."EVNSpectralLine" alter column "channelSensitivity_value" drop default;
alter table if exists "pdm"."EVNSpectralLine" add column "channelSensitivity_unit" varchar(255) not null default 'mJy';
alter table if exists "pdm"."EVNSpectralLine" alter column "channelSensitivity_unit" drop default;
