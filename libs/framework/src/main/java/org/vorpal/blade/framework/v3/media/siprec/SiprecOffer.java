package org.vorpal.blade.framework.v3.media.siprec;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.vorpal.blade.framework.v3.crud.MimeHelper;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/// The offer a SIPREC client (an SBC) sends to a recording server: one SDP with a
/// receive-worthy m-line per recorded stream, each carrying `a=label`, and an
/// `application/rs-metadata+xml` part saying which participant sends which stream
/// (RFC 7866, metadata in RFC 7865).
///
/// A recording server here is the listener's recording half with both legs arriving
/// in one INVITE. Each stream becomes its own network connection on the media
/// server, so the offer is split into one single-stream offer per m-line
/// ([#streamOffer]); the media server's answers are merged back into one SDP with
/// the labels kept and every stream receive-only ([#answer]). The metadata names the
/// party each stream is, so the recording and the transcript attribute speech to the
/// people on the call, not to stream numbers.
public final class SiprecOffer implements java.io.Serializable {

	private static final long serialVersionUID = 1L;

	static final String SDP = "application/sdp";
	static final String METADATA = "application/rs-metadata+xml";

	/// One participant as the metadata names them.
	public static final class Participant implements java.io.Serializable {
		private static final long serialVersionUID = 1L;
		public final String id;
		public final String aor;
		public final String name;

		Participant(String id, String aor, String name) {
			this.id = id;
			this.aor = aor;
			this.name = name;
		}

		/// The user part of the participant's address: the number, for a phone.
		public String user() {
			if (aor == null) {
				return null;
			}
			String a = aor.replaceFirst("^(sips?|tel):", "");
			int at = a.indexOf('@');
			return (at > 0) ? a.substring(0, at) : a;
		}

		/// A party label for the transcript: the display name, else the address's user part.
		public String party() {
			if (name != null && !name.trim().isEmpty()) {
				return name.trim();
			}
			return (aor == null) ? id : user();
		}
	}

	private final String session;
	private final List<String> media;
	private final List<String> labels;
	private final Map<String, Participant> senders;

	private SiprecOffer(String session, List<String> media, List<String> labels, Map<String, Participant> senders) {
		this.session = session;
		this.media = media;
		this.labels = labels;
		this.senders = senders;
	}

	/// Parse a recording session's body. Throws when it has no SDP; metadata is
	/// optional (a client may send it later in an UPDATE), in which case no stream has
	/// a sender yet.
	public static SiprecOffer parse(String body, String contentType) {
		String sdp = null;
		String xml = null;
		if (contentType != null && contentType.toLowerCase().startsWith("multipart/")) {
			for (MimeHelper.MimePart part : MimeHelper.parseParts(body, contentType)) {
				String type = part.getContentType() == null ? "" : part.getContentType().toLowerCase();
				if (type.startsWith(SDP)) {
					sdp = part.body;
				} else if (type.startsWith(METADATA)) {
					xml = part.body;
				}
			}
		} else if (contentType != null && contentType.toLowerCase().startsWith(SDP)) {
			sdp = body;
		}
		if (sdp == null) {
			throw new IllegalArgumentException("a recording session offer carries an SDP");
		}
		String[] lines = sdp.replace("\r\n", "\n").split("\n");
		StringBuilder sessionPart = new StringBuilder();
		List<String> sections = new ArrayList<>();
		List<String> found = new ArrayList<>();
		StringBuilder current = null;
		String label = null;
		for (String line : lines) {
			if (line.isEmpty()) {
				continue;
			}
			if (line.startsWith("m=")) {
				if (current != null) {
					sections.add(current.toString());
					found.add(label);
				}
				current = new StringBuilder();
				label = null;
			}
			if (current == null) {
				sessionPart.append(line).append("\r\n");
			} else {
				current.append(line).append("\r\n");
				if (line.startsWith("a=label:")) {
					label = line.substring("a=label:".length()).trim();
				}
			}
		}
		if (current != null) {
			sections.add(current.toString());
			found.add(label);
		}
		return new SiprecOffer(sessionPart.toString(), sections, found,
				(xml == null) ? new LinkedHashMap<>() : senders(xml));
	}

	/// How many streams are offered.
	public int streams() {
		return media.size();
	}

	/// The label of stream `i`, or null when the client gave none.
	public String label(int i) {
		return labels.get(i);
	}

	/// Who sends stream `i`, from the metadata; null when it does not say.
	public Participant sender(int i) {
		String l = labels.get(i);
		return (l == null) ? null : senders.get(l);
	}

	/// A single-stream offer for stream `i`: the session lines and that m-line's section.
	public String streamOffer(int i) {
		return session + media.get(i);
	}

	/// The answer to the whole offer, from the media server's answer to each
	/// [#streamOffer] in order: the first answer's session lines, then each answer's
	/// m-line section with its stream's label and `a=recvonly`. A recording server
	/// never sends media back, whatever the media server answered.
	public String answer(List<String> perStream) {
		if (perStream.size() != media.size()) {
			throw new IllegalArgumentException(media.size() + " streams were offered, " + perStream.size() + " answered");
		}
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < perStream.size(); i++) {
			String[] lines = perStream.get(i).replace("\r\n", "\n").split("\n");
			boolean inMedia = false;
			for (String line : lines) {
				if (line.isEmpty()) {
					continue;
				}
				if (line.startsWith("m=")) {
					inMedia = true;
				}
				if (!inMedia) {
					if (i == 0) {
						out.append(line).append("\r\n");
					}
					continue;
				}
				switch (line) {
				case "a=sendrecv":
				case "a=sendonly":
				case "a=recvonly":
				case "a=inactive":
					continue;
				default:
					if (line.startsWith("a=label:")) {
						continue;
					}
					out.append(line).append("\r\n");
				}
			}
			if (labels.get(i) != null) {
				out.append("a=label:").append(labels.get(i)).append("\r\n");
			}
			out.append("a=recvonly\r\n");
		}
		return out.toString();
	}

	/// Stream label to sending participant, from RFC 7865 metadata. A stream names its
	/// label; a participant-stream association names the streams a participant sends.
	static Map<String, Participant> senders(String xml) {
		Map<String, Participant> byLabel = new LinkedHashMap<>();
		try {
			DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
			f.setNamespaceAware(true);
			f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			f.setExpandEntityReferences(false);
			DocumentBuilder b = f.newDocumentBuilder();
			Document doc = b.parse(new InputSource(new StringReader(xml)));
			Map<String, Participant> participants = new LinkedHashMap<>();
			for (Element p : children(doc.getDocumentElement(), "participant")) {
				String id = p.getAttribute("participant_id");
				String aor = null;
				String name = null;
				for (Element n : children(p, "nameID")) {
					aor = n.getAttribute("aor");
					for (Element nm : children(n, "name")) {
						name = nm.getTextContent();
					}
				}
				participants.put(id, new Participant(id, aor, name));
			}
			Map<String, String> labelOfStream = new LinkedHashMap<>();
			for (Element s : children(doc.getDocumentElement(), "stream")) {
				for (Element l : children(s, "label")) {
					labelOfStream.put(s.getAttribute("stream_id"), l.getTextContent().trim());
				}
			}
			for (Element a : children(doc.getDocumentElement(), "participantstreamassoc")) {
				Participant who = participants.get(a.getAttribute("participant_id"));
				for (Element send : children(a, "send")) {
					String label = labelOfStream.get(send.getTextContent().trim());
					if (who != null && label != null) {
						byLabel.put(label, who);
					}
				}
			}
		} catch (Exception e) {
			throw new IllegalArgumentException("the recording metadata could not be read: " + e.getMessage(), e);
		}
		return byLabel;
	}

	private static List<Element> children(Element parent, String localName) {
		List<Element> out = new ArrayList<>();
		NodeList nodes = parent.getChildNodes();
		for (int i = 0; i < nodes.getLength(); i++) {
			Node n = nodes.item(i);
			if (n instanceof Element) {
				String name = (n.getLocalName() != null) ? n.getLocalName() : n.getNodeName();
				if (name.equals(localName)) {
					out.add((Element) n);
				}
			}
		}
		return out;
	}
}
