-- The network that owns each address (its autonomous system, from DB-IP's
-- ASN file) and its host name (reverse DNS), shown beside its location.
-- Every row is located again so the rows located before this get them too.
-- applied-if: column BLADE_NETWORK_ADDRESS.AS_NUMBER
ALTER TABLE BLADE_NETWORK_ADDRESS ADD (AS_NUMBER NUMBER(19), AS_NAME VARCHAR2(128 CHAR), HOST_NAME VARCHAR2(255 CHAR));
UPDATE BLADE_NETWORK_ADDRESS SET LOCATED_AT = NULL;
