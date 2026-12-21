-- A face for Vorpal Phone accounts: the snapshot a person takes when they sign
-- up (or the first time they send a call link), a 256 by 256 JPEG of about
-- 20 KB that blade-phone re-encodes, so no camera metadata is kept. It is drawn
-- on the card a messaging app shows for the person's call links. Null until the
-- person takes one; the card then shows the camera icon.
-- applied-if: column BLADE_PHONE_ACCOUNT.PHOTO
ALTER TABLE BLADE_PHONE_ACCOUNT ADD COLUMN PHOTO MEDIUMBLOB NULL;
