-- Every network address the maps have seen that no configured site claims,
-- with where it is: from the geo-IP file for a public address, from the site
-- of the server that saw it for a private one. The dashboard records and
-- locates them; Trace records the hops of the calls it shows. The sites in
-- the dashboard's settings still claim first; this only places the rest.
-- applied-if: table BLADE_NETWORK_ADDRESS
CREATE TABLE BLADE_NETWORK_ADDRESS (
   ADDRESS      VARCHAR(255) NOT NULL PRIMARY KEY,
   SEEN_AS      VARCHAR(16),
   SEEN_BY      VARCHAR2(64 CHAR),
   FIRST_SEEN   TIMESTAMP NOT NULL,
   LAST_SEEN    TIMESTAMP NOT NULL,
   SEEN_COUNT   NUMBER(19) DEFAULT 1 NOT NULL,
   CITY         VARCHAR2(128 CHAR),
   REGION       VARCHAR2(128 CHAR),
   COUNTRY      VARCHAR(2),
   LAT          NUMBER(9,6),
   LON          NUMBER(9,6),
   LOCATED_FROM VARCHAR2(64 CHAR),
   LOCATED_AT   TIMESTAMP
);
CREATE INDEX BLADE_NETWORK_ADDRESS_SEEN ON BLADE_NETWORK_ADDRESS (LAST_SEEN);
CREATE INDEX BLADE_NETWORK_ADDRESS_TODO ON BLADE_NETWORK_ADDRESS (LOCATED_AT);
