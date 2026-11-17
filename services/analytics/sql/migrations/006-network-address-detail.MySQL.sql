-- The network that owns each address (its autonomous system, from DB-IP's
-- ASN file) and its host name (reverse DNS), shown beside its location.
-- Every row is located again so the rows located before this get them too.
-- applied-if: column BLADE_NETWORK_ADDRESS.AS_NUMBER
ALTER TABLE BLADE_NETWORK_ADDRESS ADD COLUMN AS_NUMBER BIGINT, ADD COLUMN AS_NAME VARCHAR(128), ADD COLUMN HOST_NAME VARCHAR(255);
UPDATE BLADE_NETWORK_ADDRESS SET LOCATED_AT = NULL;
