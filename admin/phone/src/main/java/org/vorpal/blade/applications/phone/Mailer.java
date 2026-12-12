package org.vorpal.blade.applications.phone;

import java.util.Properties;

/// Mail to a person about their account: the verification link and the password-reset link. Plain
/// text over SMTP with the settings in [AccountSettings], the same way the dashboard sends its
/// notices.
final class Mailer {

	private Mailer() {
	}

	static void send(AccountSettings cfg, String to, String subject, String text) throws Exception {
		Properties p = new Properties();
		p.put("mail.smtp.host", cfg.getSmtpHost());
		p.put("mail.smtp.port", String.valueOf(cfg.getSmtpPort()));
		p.put("mail.smtp.starttls.enable", String.valueOf(cfg.isSmtpStartTls()));
		p.put("mail.smtp.starttls.required", String.valueOf(cfg.isSmtpStartTls()));
		p.put("mail.smtp.ssl.enable", String.valueOf(cfg.getSmtpPort() == 465));
		p.put("mail.smtp.connectiontimeout", "10000");
		p.put("mail.smtp.timeout", "10000");
		boolean auth = cfg.getSmtpUser() != null && !cfg.getSmtpUser().isEmpty();
		p.put("mail.smtp.auth", String.valueOf(auth));
		javax.mail.Session session = javax.mail.Session.getInstance(p, !auth ? null : new javax.mail.Authenticator() {
			@Override
			protected javax.mail.PasswordAuthentication getPasswordAuthentication() {
				return new javax.mail.PasswordAuthentication(cfg.getSmtpUser(), cfg.getSmtpPassword());
			}
		});
		javax.mail.internet.MimeMessage m = new javax.mail.internet.MimeMessage(session);
		m.setFrom(new javax.mail.internet.InternetAddress(cfg.getMailFrom()));
		m.addRecipient(javax.mail.Message.RecipientType.TO, new javax.mail.internet.InternetAddress(to));
		m.setSubject(subject, "UTF-8");
		m.setText(text, "UTF-8");
		javax.mail.Transport.send(m);
	}
}
