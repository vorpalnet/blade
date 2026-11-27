package org.vorpal.blade.applications.dashboard;

import java.io.StringReader;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// A parked event as [BusServlet] lists it, read from the broker's XML
/// rendering of a message on the error queue.
final class ParkedEvents {

	private static final Logger logger = Logger.getLogger(ParkedEvents.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private ParkedEvents() {
	}

	/// One parked message's headers, from the broker's XML rendering of it:
	/// `{id, at, type, subject, eventId, reason}`.
	static ObjectNode message(String xml) {
		try {
			DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
			f.setNamespaceAware(true);
			f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			Document doc = f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
			ObjectNode row = MAPPER.createObjectNode();
			row.put("id", text(doc, "JMSMessageID"));
			String at = text(doc, "JMSTimestamp");
			if (at != null && at.matches("\\d+")) {
				row.put("at", Long.parseLong(at));
			}
			NodeList props = doc.getElementsByTagNameNS("*", "property");
			for (int i = 0; i < props.getLength(); i++) {
				Element p = (Element) props.item(i);
				String value = p.getTextContent() == null ? null : p.getTextContent().trim();
				switch (p.getAttribute("name")) {
				case "eventType":
					row.put("type", value);
					break;
				case "eventSubject":
					row.put("subject", value);
					break;
				case "eventId":
					row.put("eventId", value);
					break;
				case "JMS_BEA_DeliveryFailureReason":
					row.put("reason", reason(value));
					break;
				default:
					break;
				}
			}
			return row;
		} catch (Exception e) {
			logger.log(Level.FINE, "unreadable parked message", e);
			return null;
		}
	}

	/// A parked message's body, from the broker's XML rendering of it: the
	/// CloudEvent the application published, as JSON; its text when it is not
	/// JSON; null when the rendering carries no body.
	static JsonNode body(String xml) {
		try {
			DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
			f.setNamespaceAware(true);
			f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			Document doc = f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
			String text = text(doc, "Text");
			if (text == null) {
				return null;
			}
			try {
				return MAPPER.readTree(text);
			} catch (Exception notJson) {
				return MAPPER.getNodeFactory().textNode(text);
			}
		} catch (Exception e) {
			logger.log(Level.FINE, "unreadable parked message body", e);
			return null;
		}
	}

	/// The broker's reason for parking a message, in words. 2 is the
	/// redelivery limit reached; any other code is shown as its number.
	static String reason(String code) {
		return "2".equals(code) ? "a subscriber failed it until the redelivery limit"
				: (code == null ? null : "broker reason " + code);
	}

	private static String text(Document doc, String local) {
		NodeList n = doc.getElementsByTagNameNS("*", local);
		return n.getLength() == 0 ? null : n.item(0).getTextContent().trim();
	}

	/// What every parked event adds up to, from their headers ([#message]
	/// rows, each with its `server`): `{count, oldest, newest, types: {type: n},
	/// servers: {server: n}}`. The window says whether anything is failing now or
	/// the events are left from a moment that is over, which the oldest few the
	/// table lists cannot say.
	static ObjectNode summarize(Iterable<? extends JsonNode> rows) {
		ObjectNode out = MAPPER.createObjectNode();
		ObjectNode types = MAPPER.createObjectNode(), servers = MAPPER.createObjectNode();
		long count = 0, oldest = Long.MAX_VALUE, newest = Long.MIN_VALUE;
		for (JsonNode r : rows) {
			count++;
			if (r.has("at")) {
				long at = r.path("at").asLong();
				oldest = Math.min(oldest, at);
				newest = Math.max(newest, at);
			}
			String type = r.path("type").asText("unknown");
			types.put(type, types.path(type).asLong() + 1);
			String server = r.path("server").asText("unknown");
			servers.put(server, servers.path(server).asLong() + 1);
		}
		out.put("count", count);
		if (oldest != Long.MAX_VALUE) {
			out.put("oldest", oldest);
			out.put("newest", newest);
		}
		out.set("types", types);
		out.set("servers", servers);
		return out;
	}
}
