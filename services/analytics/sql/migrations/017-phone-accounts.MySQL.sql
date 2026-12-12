-- Accounts for the video phone (admin/phone): a person signs in with an email
-- address and a password and is called at HANDLE@<aorDomain>. PASSWORD_HASH is
-- PBKDF2 with its own salt and work factor in the value; no password is stored.
-- VERIFIED is when the person proved they read mail at EMAIL, null until then.
-- FAILED_LOGINS and LOCKED_UNTIL slow down password guessing. A session is the
-- browser's cookie: only the SHA-256 of its value is kept, so this table cannot
-- sign anyone in. An email token is a verification or password-reset link, kept
-- the same way, used once.
-- applied-if: table BLADE_PHONE_ACCOUNT
CREATE TABLE BLADE_PHONE_ACCOUNT (
   ID            VARCHAR(36) NOT NULL PRIMARY KEY,
   EMAIL         VARCHAR(254) NOT NULL,
   HANDLE        VARCHAR(32) NOT NULL,
   DISPLAY_NAME  VARCHAR(64),
   PASSWORD_HASH VARCHAR(200) NOT NULL,
   VERIFIED      DATETIME(3),
   CREATED       DATETIME(3) NOT NULL,
   FAILED_LOGINS INT NOT NULL DEFAULT 0,
   LOCKED_UNTIL  DATETIME(3),
   STATE         VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
);
CREATE UNIQUE INDEX BLADE_PHONE_ACCOUNT_EMAIL ON BLADE_PHONE_ACCOUNT (EMAIL);
CREATE UNIQUE INDEX BLADE_PHONE_ACCOUNT_HANDLE ON BLADE_PHONE_ACCOUNT (HANDLE);
CREATE TABLE BLADE_PHONE_SESSION (
   TOKEN_HASH    VARCHAR(64) NOT NULL PRIMARY KEY,
   ACCOUNT_ID    VARCHAR(36) NOT NULL,
   CREATED       DATETIME(3) NOT NULL,
   EXPIRES       DATETIME(3) NOT NULL,
   LAST_SEEN     DATETIME(3),
   DEVICE        VARCHAR(200)
);
CREATE INDEX BLADE_PHONE_SESSION_ACCOUNT ON BLADE_PHONE_SESSION (ACCOUNT_ID);
CREATE TABLE BLADE_PHONE_EMAIL_TOKEN (
   TOKEN_HASH    VARCHAR(64) NOT NULL PRIMARY KEY,
   ACCOUNT_ID    VARCHAR(36) NOT NULL,
   PURPOSE       VARCHAR(16) NOT NULL,
   CREATED       DATETIME(3) NOT NULL,
   EXPIRES       DATETIME(3) NOT NULL,
   USED          DATETIME(3)
);
CREATE INDEX BLADE_PHONE_EMAIL_TOKEN_ACCOUNT ON BLADE_PHONE_EMAIL_TOKEN (ACCOUNT_ID);
