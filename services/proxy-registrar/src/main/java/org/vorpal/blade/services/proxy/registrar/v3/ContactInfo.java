package org.vorpal.blade.services.proxy.registrar.v3;

import java.io.Serializable;

import javax.servlet.sip.Address;

public class ContactInfo implements Serializable {
	private static final long serialVersionUID = 1L;
	private Address address;
	private long expiration;

	public ContactInfo(Address address, long expiration) {
		this.address = address;
		this.expiration = expiration;
	}

	public Address getAddress() {
		return address;
	}

	public void setAddress(Address address) {
		this.address = address;
	}

	/// The RFC 8599 provider of a push binding (`pn-provider` on the contact URI), or null for a
	/// contact that can be called directly. A push binding names a device that is asleep: calling
	/// it means waking it with a push and waiting for it to register a live contact.
	public String pushProvider() {
		javax.servlet.sip.URI uri = (address == null) ? null : address.getURI();
		return (uri instanceof javax.servlet.sip.SipURI) ? ((javax.servlet.sip.SipURI) uri).getParameter("pn-provider") : null;
	}

	/// The push binding's subscription (`pn-prid`), as its sender wrote it; null for a live contact.
	public String pushHandle() {
		javax.servlet.sip.URI uri = (address == null) ? null : address.getURI();
		return (uri instanceof javax.servlet.sip.SipURI) ? ((javax.servlet.sip.SipURI) uri).getParameter("pn-prid") : null;
	}

	public long getExpiration() {
		return expiration;
	}

	public void setExpiration(long expiration) {
		this.expiration = expiration;
	}

}