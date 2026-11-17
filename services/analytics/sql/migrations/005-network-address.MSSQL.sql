-- Every network address the maps have seen that no configured site claims,
-- with where it is: from the geo-IP file for a public address, from the site
-- of the server that saw it for a private one. The dashboard records and
-- locates them; Trace records the hops of the calls it shows. The sites in
-- the dashboard's settings still claim first; this only places the rest.
-- applied-if: table BLADE_NETWORK_ADDRESS
CREATE TABLE BLADE_NETWORK_ADDRESS (
   ADDRESS      VARCHAR(255) NOT NULL PRIMARY KEY,
   SEEN_AS      VARCHAR(16),
   SEEN_BY      NVARCHAR(64),
   FIRST_SEEN   DATETIME2(3) NOT NULL,
   LAST_SEEN    DATETIME2(3) NOT NULL,
   SEEN_COUNT   BIGINT DEFAULT 1 NOT NULL,
   CITY         NVARCHAR(128),
   REGION       NVARCHAR(128),
   COUNTRY      VARCHAR(2),
   LAT          DECIMAL(9,6),
   LON          DECIMAL(9,6),
   LOCATED_FROM NVARCHAR(64),
   LOCATED_AT   DATETIME2(3)
);
CREATE INDEX BLADE_NETWORK_ADDRESS_SEEN ON BLADE_NETWORK_ADDRESS (LAST_SEEN);
CREATE INDEX BLADE_NETWORK_ADDRESS_TODO ON BLADE_NETWORK_ADDRESS (LOCATED_AT);
GO
