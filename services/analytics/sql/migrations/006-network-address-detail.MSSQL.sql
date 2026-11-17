-- The network that owns each address (its autonomous system, from DB-IP's
-- ASN file) and its host name (reverse DNS), shown beside its location.
-- Every row is located again so the rows located before this get them too.
-- applied-if: column BLADE_NETWORK_ADDRESS.AS_NUMBER
ALTER TABLE BLADE_NETWORK_ADDRESS ADD AS_NUMBER BIGINT, AS_NAME NVARCHAR(128), HOST_NAME NVARCHAR(255);
GO
UPDATE BLADE_NETWORK_ADDRESS SET LOCATED_AT = NULL;
GO
