# proto/videophone: Vorpal Phone, a video phone for iOS and Android browsers

One HTML5 app that works like a phone's own video calling: open it, tap a person, and their phone
rings with your picture. It runs in Safari on iOS and Chrome on Android, installs to the home
screen, and needs no app store. Calls are SIP on the network side, through the BLADE WebRTC
gateway, so the same app also calls ordinary phone numbers.

Served at `/blade/videophone` on the AdminServer (`blade-videophone.war`).

## How it works

- **Signaling:** the phone app's client library (`blade-webrtc.js`, copied in from
  `admin/phone` at build time) holds one WebSocket to the `webrtc` gateway on the engines. The
  gateway registers the browser with the registrar on its behalf, so it can be called while the
  page is open.
- **Browser to browser:** the call is dialed as `sip:<address>;person`. FSMAR's webrtc state sends
  a Request-URI carrying `;person` to `proxy-registrar`, which rings every browser that person has
  registered. Media is peer to peer: video and audio both ways, DTLS-SRTP, no media server.
- **Phone numbers:** dialed as `+1...`. The gateway anchors the call on the media server, because a
  phone cannot do ICE or DTLS. The far end sends no video, so the page shows the person's initial
  and a keypad for menus.
- **Accounts:** with `accounts.enabled` in `blade-phone.json`, the page asks the person to sign in
  or create an account (an email address, a password, and a name to be called at). The phone app
  sets a sign-in cookie that lasts 30 days, so the page signs in by itself after that. The page
  then asks the phone app for a gateway token for the account's own address. An iPhone keeps the
  home-screen app's cookies apart from Safari's, so a person signs in once inside the installed
  app. Links mailed to confirm the address or reset the password open the page with `?verify=` or
  `?reset=`.
- **Guests:** with accounts off and `allowGuests` on, the person picks a name and nothing checks
  who they are. `?as=<name>@<domain>` makes the page a guest by that name, for the headless tests.
- **Call links:** someone signed in taps Send a link, and the phone's share sheet sends the link
  alone, `/blade/phone/api/v1/c/<secret>?name=<name>`. That page is written for messaging apps:
  Messages, WhatsApp and Slack fetch it with no script and show its title, "Conference with Jeff",
  under a picture drawn for the link: the camera, a label for each choice, and "Vorpal Phone · tap
  to join", on Vorpal purple. A browser goes straight on to `?call=<secret>&name=<name>` here.
  Whoever opens it needs no account: the link alone gets a token, and one tap joins the link's own
  media-server room and rings the sender, whose signed-in phone joins it by itself. A link is a
  conference: five people can open the same one, each under the name they type (prefilled from the
  link) and an address of their own (`yolanda--3f2a.afb1cd`), and later arrivals walk into the room
  the sender is in. Everyone sees one picture, whoever is talking, at full size; the room finds
  the talker by ear, and the picture changes with no renegotiation. A deployment without media
  server features makes a link a plain call to the sender. A link works for `accounts.linkHours`
  (24 by default), as often as it is tapped. Before it goes, the sender sets up how the call
  starts: their camera on or off, and, where the deployment has media server features, Record,
  their captions in a language, and Alice. The choices ride in the link too
  (`&cam=off&rec=1&cc=es&alice=1`); the page that opens it shows them, to keep or change, and turns
  them on as the call connects, signed in or not, and the sender's phone turns on its own captions
  in its language. Someone already signed in who opens a link joins the room as themselves, and
  the sender's phone rings. A link still works with `allowGuests` off. The link's token reaches the
  sender and nobody else: the gateway refuses it every other address but the rooms in
  `accounts.linkRooms`, which is where the link's room is.
- **Changing networks:** a call goes on when the phone moves from Wi-Fi to cellular. The page's
  socket closes, the gateway holds the call (`resumeSeconds` in `webrtc.json`, 30 by default), and
  the page reconnects, takes the call back and finds a new media path. The screen says
  Reconnecting meanwhile. A call already moved onto the media server does not yet survive this.
- **Call alerts (Web Push):** with the person's permission the app subscribes to push and sends the
  subscription when it registers; the gateway registers it as a push binding (RFC 8599) beside the
  live contact. With alerts on, the app puts its line down when it goes to the background. A call
  then finds only the push binding: proxy-registrar pushes "jeff is calling" to the phone and waits
  (30 s); tapping the notification opens the app, which registers again, and the registrar hands it
  the call, which it answers.
- **Media server features (optional):** a deployment may overlay `assets/features.js`, which the
  page loads at start and goes without when it is absent. Gryphon's (`gryphon/videophone-node`)
  adds Record, Captions with translation, Alice, Hold and Add person. A call between two browsers
  never touches a media server, so the first of those pressed moves the call into a room on one:
  both browsers join the room, and each puts the direct call down only once it sees the other
  there, so the sound does not drop. The gateway carries the request as a ring with the action
  `anchor`.
- **The phone's contacts:** where the browser has the contact picker (Chrome on Android; Safari
  only behind a feature flag), Add someone and Send a link offer "Choose from my contacts", and the
  page sees only the person picked. A page cannot write to Contacts, so "Save these people to this
  phone's Contacts" hands the phone a vCard to add. Each card links back with `?dial=<address>`, so
  tapping it in Contacts opens the app with that person in the dial box. On Android the installed
  app is also a share target: a contact or a number shared to it opens Add someone filled in.
- **Home screen:** opened in a browser, the home screen carries a card on putting the app there.
  Chrome on Android gets one Install button (the browser's own install sheet); Safari offers no
  such sheet, so iPhones get the taps, Share and then Add to Home Screen. "Not now" shrinks it to a
  line at the bottom.
- **Missed-call badge:** calls missed while the app was out of sight are counted on its
  home-screen icon, whether the page or a push saw them. Opening the app clears the count.
- **The name, people and recent calls** are kept in the browser (localStorage), not on
  the server.

## What it needs on the server

- `blade-phone` and this WAR on the AdminServer; `webrtc` and `proxy-registrar` on the engines.
- `turnServer` and `turnSecret` in `blade-phone.json` for the relay (coturn with
  `use-auth-secret`, the same secret).
- For call alerts: `vapidPublicKey`, `vapidPrivateKey` and `vapidSubject` in
  `proxy-registrar.json`, and the same `vapidPublicKey` in `blade-phone.json`.
- `accounts.enabled` (or `allowGuests`) on in `blade-phone.json`, the account tables in the
  analytics database (`upgrade.sh`), and a participant role in both `participantRoles` there and
  `browserRoles` in `webrtc.json`: account and guest tokens carry it.
- In `fsmar.json`, state `webrtc`, before the state's default:
  `${requestURI} matches '.*;person([;?>].*)?'` → `proxy-registrar`.
- Phone numbers reach the network only where the webrtc state has a rule sending them to the
  gateway (the same rules the browser phone uses).

## Limits today

- **Call alerts on iOS** need the app on the home screen (iOS 16.4 or later) and come as one
  notification with its sound, not a full-screen ringing call; that needs a native app (CallKit).
  The caller waits while the person taps it and the app opens.
- **The TURN relay is UDP only.** It carries calls between phones that cannot reach each other
  directly (most cellular networks); a network that blocks UDP altogether still needs TURN over
  TLS on 443. `?relay=1` on the page sends every call through the relay, to test it.
- **One call at a time.** A second call arriving during a call is not refused yet: the client
  library starts the new call and drops the media of the one in progress.
- **Contacts stay apart:** the app keeps its own people list. The phone's Contacts feed it one
  person at a time and take it back as vCards, but nothing keeps the two in step, and a call never
  shows on the phone's own call list (that, like a ringing call on a locked screen, needs a native
  app).
- **iOS:** the page cannot choose earpiece or speaker, and the camera stops while the app is in
  the background.
