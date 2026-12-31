# 📡 All Radio Tools

**Everything that transmits around you, in one Android app.**

All Radio Tools brings together tools to explore Wi-Fi, Bluetooth, the mobile network, GNSS, NFC and, with a HackRF (or an RTL-SDR, an Airspy or a PlutoSDR), the radio waves themselves: aircraft, gliders, radiosondes, ships, drones, satellites, walkie-talkies, sensors and meters. NFC tags and contactless cards too.

> 🌍 Available in 22 languages (it follows the phone's language). Written in Kotlin with Jetpack Compose and Material 3.
>
> 🇫🇷 [Version française](README.fr.md)

---

## 📲 Install

1. Download the latest `AllRadioTools-vX.Y.apk` from the [Releases](https://github.com/ToftMalone/All-Radio-Tools/releases) page.
2. Allow installs from this source when Android asks.
3. Later updates are offered **inside the app**: it compares its version with the latest GitHub release.

**Requirements:** Android 12 or later (API 31). The app targets Android 17.

---

## 🧰 Tools

The home screen offers six networks. Each one has its dashboard, its main tool in the floating dock and a "Tools" page. The search at the top finds any tool by its name, by an everyday word (car, storm, doorbell, plane…), by a protocol (P25, D-STAR, DMR…) or by a frequency, and marks those the plugged-in radio cannot run.

### 📶 Wi-Fi

The Tools page sorts them in four groups: Analysis, Local network, Internet and Security.

The **dashboard gives advice** about the network you are on, from the scan, three at a time and most pressing first: open, WEP, old WPA or TKIP protection, WPS left on, protected management frames off, the box's 5 GHz heard well while the phone sits on 2.4 GHz, a nearer access point of the same network, a crowded channel, a 2.4 GHz channel between 1, 6 and 11, 40 MHz on 2.4 GHz among neighbours, and a radar (DFS) channel, or the box just leaving one. Each can be put away.

| Tool | What it does |
| --- | --- |
| Wi-Fi scanner | Nearby networks, channels, congestion, access points of the connected network |
| Coverage map | Walk around and the map draws itself: in **augmented reality** (ARCore, ToF sensor when available) the floor is coloured under your feet like in WiFiman; without ARCore, a step counter and the compass trace your path |
| Wi-Fi distance (RTT) | Distance to the access points that support 802.11mc (FTM), to a metre or two, without connecting |
| Wi-Fi Direct | Nearby Wi-Fi Direct devices |
| Wi-Fi Aware | What the phone's Wi-Fi Aware (NAN) supports, and the nearby phones with the tool open, with their distance through Wi-Fi RTT; wave at them to test the link |
| LAN devices | Discover the devices on your network, or on another private network you type (for example behind a second router). Patient enough for a phone asleep on Wi-Fi: four pings over ten seconds, connections that wait five seconds, and three more ARP rounds over twenty seconds for a device that missed the first requests; once done, the network is still watched for three minutes and the devices that wake up appear as they do; devices are also asked by mDNS (with their names: "iPhone de Léa", "Salon TV"), SSDP, WS-Discovery and NetBIOS (Windows names), and what they say on the network by themselves (mDNS, SSDP, WS-Discovery, LLMNR) is listened to. Only an answer from a device counts: an address that only answered ARP is marked as such, since a router answering ARP for others looks the same (the devices audit checks it too); networks up to a /20 |
| Port scan | Common TCP ports of a device |
| Speed test | Like Speedtest.net's app: the fastest of Ookla's nearest servers is picked by itself, then the line runs at full speed for 10 seconds each way over **six parallel connections**. Latency, jitter, latency under load, and a CSV export |
| Ping, Traceroute, DNS | The network diagnostic classics. The traceroute also says what the path shows: two boxes in a row (double NAT), a public address shared by the operator (CGNAT), no IPv6, and packets limited under 1500 bytes (the largest that crosses whole is measured), with what they change for games and calls |
| Whois | Who owns a domain or an IP address |
| Censorship test | Like OONI Probe: whether websites, messaging apps, Tor and VPNs are blocked on the current network, and where (DNS, IP address, TLS/SNI, interception); the OONI list of a country can be added. Nothing is sent to OONI |
| Wi-Fi network audit | A score out of 100 and, for each risk, what to do about it. **Encryption**: open, WEP, WPA1, TKIP, WPA2/WPA3 transition, WPS, protected management frames, factory network name, hidden network, old hardware. **Fake access points**: the same name broadcast open or less protected, by another maker or with a software address. **Man in the middle**: first router on the path, rogue DHCP, extra IPv6 routers, DNS answers rewritten (a name that cannot exist, known addresses), HTTPS intercepted, encrypted DNS; watched again every 15 s while the page is open. **Router**: Telnet, administration over HTTP, UPnP and the ports it opened to the Internet, captive portal. Exports as a PDF report |
| Unknown Wi-Fi networks audit | Every network around, **without joining it**: only what each access point broadcasts to everyone is read (nothing is sent, no password tried). Per network, a score out of 100 and what was found: encryption (open, WEP, WPA1, TKIP, WPA2, WPA3, Enterprise), protected management frames, WPS (on, version 1.0 with PIN, not configured, locked, button only), the maker, model and serial number WPS gives away, **known flaws of the router's model** (NVD), factory name, old hardware, hidden networks, connected objects in setup mode, phone hotspots and names giving away a person or a flat, public hotspots. A neighbourhood summary in percentages, filters and sorting, and a PDF report |
| Connected devices audit | Finds the devices of the network (and keeps looking while it checks them, for the ones that wake up), checks all 65,535 TCP ports of each (hundreds at once, a minute or two per device), and recognises the software and version behind the open ones (SSH, FTP, SMTP and web banners, MySQL, dnsmasq, SNMP, UPnP descriptions). Flags what is risky (Telnet, SMB 1, VNC without password, Android debugging, Docker API…) and **tries what an intruder would**, stopping as soon as it has the answer: anonymous logins on FTP, Redis, MQTT, Memcached and SNMP, the SNMP “private” community, 3 factory passwords at most on Telnet, SSH, FTP and web pages, smart home panels left without password (Tasmota, ESPHome, Shelly, OctoPrint, Node-RED, Home Assistant), camera streams (RTSP) watchable without password, the EternalBlue (MS17-010) check on Windows file sharing, export ciphers and renegotiation on TLS, expired certificates, short keys and MD5/SHA-1 signatures. Also lists the ports the router opened to each device by UPnP. Nothing found is ever used. Known vulnerabilities come from the **NVD** (NIST), with their severity, whether they are exploited in the wild (CISA) and the version that fixes them; only product names and versions are sent. Each one is **confirmed** when a harmless handshake shows it on the device (SSH algorithms: Terrapin, CBC; TLS: SSL 3.0, TLS 1.0/1.1, 3DES, RC4), **to check** when only its version says so, and set aside when it needs local access, lies in a client tool or was ruled out. The firmware of the router and of devices that describe themselves (UPnP) is looked up too, its flaws to check since its version cannot be read. Exports as a PDF report |
| VPN leak test | With a VPN on: the address and country the Internet sees, DNS answered outside the VPN, IPv6 leaving with the real address, and apps able to go around the VPN, with the Android settings that close each leak |

The Internet tools (speed test, ping, traceroute, DNS lookup, whois, censorship test) and the port scan are **available over Wi-Fi only**: when the phone is not connected to Wi-Fi, they are greyed out and say so.

### 🔵 Bluetooth

While a device is connected, the dashboard warns when Bluetooth may stutter: the phone's Wi-Fi on 2.4 GHz (the two take turns on one antenna), or many loud 2.4 GHz networks around.

| Tool | What it does |
| --- | --- |
| BLE scanner | Nearby devices with filters and identification (manufacturer, model, services) |
| BLE device | GATT exploration of a device |
| Hot/Cold | Find a device by its signal |
| Nearby trackers | The trackers heard right now (AirTag, Find My accessories, AirPods, Google tags, Galaxy SmartTag, Tile, Chipolo, Pebblebee), live, each with a **drawing faithful to the real object**, its rough distance and whether it is away from its owner, with "play sound" for AirTags, AirPods and Find Hub tags (SmartTag and Tile only ring for their owner) and Hot/Cold to find it |
| Bluetooth devices audit | Connects to the devices you pick and shows what a stranger in range can do without pairing: values read, settings accepted (tried by sending back the value already there, so nothing changes), firmware update services (Nordic DFU, TI OAD, Silicon Labs, Telink, Realtek, Dialog, mcumgr) and serial bridges open to anyone, health data, serial numbers, keyboards answering before pairing, fixed addresses, chips with published flaws (SweynTooth) and firmware flaws from the NVD, each **confirmed** or **to check**, with what to do. Exports as a PDF report |
| Identity leaks | What Bluetooth gives away about people, read without connecting: first names in device names ("AirPods de Thomas", "Thomas's iPhone"), fixed addresses and serial pieces that let a device be followed, what an iPhone says about its user (screen, call, driving), the phone number and e-mail hashes sent by AirDrop and Wi-Fi password sharing, readings broadcast in the clear; Bluetooth classic devices that answer anyone's search (car kits, speakers, phones left visible) with their name and fixed address; only what is nearby (your paired devices included when they are), with how to fix each |
| Nearby sharing | The devices sharing with **AirDrop** or **Quick Share**, and those ready to receive: name and type when they are visible to everyone, signal, and one tap to look for one with Hot/Cold. Quick Share receivers of your Wi-Fi network too. Listening only: nothing is sent, nobody is told, and the phone number and e-mail hashes AirDrop broadcasts are not shown |
| Smart glasses | Camera glasses nearby: Ray-Ban Meta and Oakley Meta (Luxottica 0x0D53), Snap Spectacles (0x03C2, service 0xFE45), Meta glasses or Quest headsets (0x058E, 0x01AB, services 0xFD5F, 0xFEB7, 0xFEB8), HeyCyan-based glasses (Nilox…), Vuzix, and display-only glasses (Even Realities) told apart. Each match shows its evidence, a confidence and a rough distance; an alert distance (close, room, far) and a **background watch** that alerts with the app closed. Identifiers checked against the Bluetooth SIG's assigned numbers; findings of [Nearby Glasses](https://github.com/yjeanrenaud/yj_nearbyglasses), [NoPeek](https://github.com/getnopeek/nopeek-android) and ZuckOff |
| Beacons | iBeacon, Eddystone, AltBeacon |
| Auracast | LE Audio broadcasts nearby (TVs, airports, gyms, conference rooms): name, quality, open or with a password |
| Earbuds battery | AirPods and Beats: left, right, case |

### 📱 Mobile network

| Tool | What it does |
| --- | --- |
| Serving cell | Identifiers and measurements of the connected cell (LTE, NR) |
| Neighbouring cells | Cells seen by the modem |
| Handover log | Cell changes while travelling, started by hand, CSV export |
| Drive test | The serving cell, its technology and signal along a trip, on a map, with KML and CSV export |
| Mobile coverage map | The 4G and 5G signal room by room, like the Wi-Fi coverage map, and the cells crossed |
| Cell tower map | Your carrier's towers, from ANFR open data (France) |
| Speed test, Ping, Traceroute, DNS lookup, Whois, Censorship test | The same tools as in Wi-Fi, **available over mobile data only**: while Wi-Fi is connected, or mobile data is off, they are greyed out and say so |
| Mobile network audit | A score out of 100 and, for each risk, what to do about it. **Connection**: how well the current technology protects you (2G, where the network does not even prove who it is, up to standalone 5G, which hides your identity), falls back to 2G, roaming, femtocells. **Watch**: whether it is on and what it saw. **Nosy carrier**, over mobile data even while Wi-Fi is on: your phone number added to web requests (header enrichment), proxies, pictures recompressed, DNS answers rewritten, HTTPS intercepted, private DNS, shared address. Exports as a PDF report |
| Fake cell detector | Watches the network, even with the app closed, for the signs of an IMSI catcher: forced 2G, test network codes, inconsistent area codes, cells without neighbours, unusually strong new cells, no matching ANFR mast nearby. Also warns of a **SIM swap** (the network refuses the SIM, or the line is cut while the cells around are received well), a SIM taken out or changed, and a **jammer** (the radio noise jumps while the cell keeps its level, GNSS included), and lists femtocells |

### 🛰️ GNSS

| Tool | What it does |
| --- | --- |
| GNSS sky | Sky plot, and a globe centred on you: the point of the Earth each satellite flies over (20,000 km up, those over Texas or India can be seen from France) and the circle beyond which none can be seen, zoomed in with two fingers or a double tap; pass prediction |
| Altitude | GNSS altitude against the barometer: the barometer pinned to the satellites, how far GNSS strays, sea-level pressure, climb and descent, height above the ellipsoid and the geoid |
| Compare positions | GNSS, network and fused position |
| Atomic clock | Satellite UTC time to the millisecond, how far ahead or behind the phone is, GPS week, leap seconds, crystal drift |
| Compass and GNSS heading | Compares the compass (corrected for declination) with the satellite heading while you walk |
| Sky mask | Where buildings or trees hide the sky, from satellites that are present but silent |
| Galileo authentication | Checks with **OSNMA** that the satellites' data really comes from Galileo: the public key checked against Galileo's Merkle tree, the ECDSA signature of the day's root key, the TESLA chain of keys disclosed every 30 s, then the tags over each satellite's orbit, clock and time; warns when data fails (spoofer) and when the phone's clock is too far off |
| Jamming and spoofing | 8 indicators watched continuously (signal strength, AGC, lost satellites, signals too alike, jumps, agreement with the network, time, mock location); a blocked sky (indoors, tunnel) is told apart from a jammer when the phone gives its AGC |

### 📲 NFC

| Tool | What it does |
| --- | --- |
| Tag reader | Chip, memory, content and identity of any tag or card (NDEF link, text, contact, Wi-Fi, location, app…), readable or locked, and what the phone itself supports (reader, card emulation, secure element) |
| Write a tag | Link, Wi-Fi, contact, text, location, phone number, SMS, email, app: every tag held to the phone while it is armed receives the content |
| Copy a tag | The NDEF content of one tag onto another (not the identifier, nor protected memory) |
| Phone as a tag | The phone acts as an NFC tag (host card emulation): touch another phone to give it a Wi-Fi network, a contact, a link, a text, a location… iPhones open links, phone numbers, SMS and emails. Read only, and only while the page is open |
| Erase or lock | Empty a tag, or make it read-only for good (asks for confirmation: it cannot be undone) |
| Bank card | What a contactless card tells any terminal, without the PIN: network, application, expiry date, country, currency and the latest payments. The full card number is never shown nor kept |
| Memory | Every page and sector the tag lets you read; MIFARE Classic sectors are opened only with the makers' public default keys |
| Antenna and reliability | Slide a tag over the phone to find where its antenna is, and measure how reliable the link stays as it moves away |

Nothing is kept once the app is closed.

### 📻 SDR (HackRF and others)

Many of the SDR decoders are ported from [OnAir](https://on-air.dev) by Kristijonas Adomaitis and the [OnAir contributors](https://github.com/adswill/OnAir-SDR/blob/main/CONTRIBUTORS.md) (GPL-3.0-or-later): ISM sensors, FLARM, Wireless M-Bus, DSC, VDL Mode 2, DECT, DMR / dPMR, Sigfox, Horus, Mode A/C, CubeSat, 406 MHz beacons, Z-Wave, SSTV, Zigbee, ANT+, FM stereo and RDS, the GSM / 4G emission detector, the ADS-B Comm-B registers, NAVTEX, HFDL, NXDN, YSF, P25, D-STAR, M17, SSDV, FLEX, Wi-SUN, Thread, WirelessHART, TETRAPOL, Iridium, GSM-R, the lightning detector and the CW, PSK31, MT63 and JS8 text modes. TETRA, the weather fax, RTTY, NOAA APT, ProtoView and the nRF24 detector come from the [PortaPack Mayhem](https://github.com/portapack-mayhem/mayhem-firmware) firmware (GPL-3.0).

> **Radios other than the HackRF (new, untested on real hardware):** the SDR tools also accept an **RTL-SDR** dongle (R820T / R820T2 / R828D tuner, 24 to 1766 MHz, or FC0012, 22 to 948 MHz, up to about 3 MS/s), an **Airspy** (R2 or Mini, 24 to 1750 MHz, used at 2.5 or 3 MS/s and resampled) and an **ADALM-Pluto / PlutoSDR** (70 MHz to 6 GHz, over its USB cable, resampled from 2.1 MS/s or more). A tool whose frequency or sample rate is out of reach of the radio plugged in says so instead of starting: the 2.4 GHz and 5.8 GHz tools (Zigbee, ANT+, drones, FPV) and the 4 MS/s ones need a HackRF (or a Pluto for 4 MS/s). The drivers were written from the open source libraries and tested against a simulated USB bus only. SDRplay radios are not supported: their driver is closed source.

| Tool | What it does |
| --- | --- |
| Spectrum analyser | Spectrum and waterfall, 1 MHz to 6 GHz; a tap puts the marker on the middle of the signal under the finger. The magnifier tells what a signal is, among some 150 kinds: it listens to it for a moment, measures its modulation, symbol rate, tones, guard interval and bursts, and runs the app's own decoders on it (DMR, TETRA, GSM, LoRa, ADS-B, AIS, POCSAG, DAB, Zigbee, radiosondes…): decoded, the kind is confirmed, else it is a guess with its likelihood |
| Transmitter hunt | Sweeps up to 6 GHz (or a part: 30 MHz – 1 GHz, bugs 380–470 MHz, mobile, 2.4 GHz, 5.8 GHz video), learns what is on the air, then flags any new transmitter: a carrier that stays on (a bug, a tracker, a camera link) or bursts caught as they come (a remote pressed, a walkie-talkie keyed up); tap one to listen to it, or to locate it; a steady DMR or TETRA carrier is named once proven by its sync patterns or training sequences |
| Find a transmitter | Walk around with the radio on one channel (5 kHz to 1 MHz wide, fixed gain): each GPS fix gets the strongest level of the second before (bursts such as a remote count too), drawn on the map from blue to red, and from a dozen readings the transmitter's position is worked out from how the level falls with distance (path-loss model fitted to the readings), with a circle of uncertainty and "further that way" when the level still rises at the edge of the walk; with a directional antenna, bearings taken by turning a full circle are crossed instead. Readings export to CSV |
| ACARS | Airliner messaging on the 3 European channels, 131 MHz |
| ADS-B | Map of aircraft on 1090 MHz, with the old Mode A/C replies (squawk, altitude), what the crew set (selected altitude and heading, QNH, autopilot modes) and the aircraft's answers to the radars (Comm-B: speeds, Mach, roll, wind and outside air when sent) |
| AIS | Map of ships on 162 MHz |
| APRS | Ham radio beacons on 144.800 MHz |
| CubeSat | AX.25 telemetry of amateur satellites and the ISS (1200 AFSK, 9600 G3RUH), next passes and automatic Doppler correction |
| Iridium | The satellite phone network at 1.6 GHz (2 MHz at the top of the band): DQPSK bursts found, demodulated and checked by their BCH codes; ring alerts give each satellite's number, spot beam, position and altitude, broadcast frames the network's own time, pager frames short messages; voice and data slots are only counted, who is paged is not shown |
| DECT | Cordless phone base stations (1880–1900 MHz): identity, carriers, slots; voice is never touched |
| DSC | Maritime digital selective calls on VHF channel 70: distress alerts, safety and routine calls, positions |
| Drones | In one list, DJI drones (video link at 2.4, 5.2 and 5.8 GHz; DroneID at 2.4 and 5.8 GHz, read when it is not encrypted: model, serial number, position, height, speed, pilot) and their remote controls, analogue FPV video, and other remote controls (ExpressLRS, Crossfire, FrSky, FlySky, Spektrum) |
| FLARM | Gliders and light aircraft on 868 MHz (both the old protocol and the one since 2024), positions around you; aircraft asking not to be tracked are only counted |
| GSM / 4G emissions | Phones, SIM-card trackers and GSM bugs transmitting nearby: the uplink bands from 700 to 2600 MHz swept a few MHz at a time, their bursts counted against the quiet floor (217 a second for a GSM call), louder when closer; nothing is decoded, and the phone itself is best put in airplane mode (above 1766 MHz, a HackRF or a PlutoSDR is needed) |
| ISM sensors | Weather stations, thermometers, energy monitors, door sensors, remotes on 433, 868, 315, 345 and 915 MHz (about 45 families, Lidl Auriol, Oregon Scientific, Hideki, Ecowitt, Davis Vantage and the Emax W6 stations sold by Otio, TechniSat, Optex or LaCrosse among them), KeeLoq and Security+ 2.0 gate and garage remotes (button and rolling code shown, never replayed), io-homecontrol (Velux, Somfy io) |
| LoRaWAN / Sigfox | Connected objects on 868 MHz: LoRaWAN headers (device address, network named from the LoRa Alliance's NetID table, counter) on SF7 to SF12, with an option to listen to all eight EU868 uplink channels at once, and Sigfox uplinks LoRaWAN 1.0 MAC commands are read in the clear (battery level and link margin of the devices, ADR, channels), and the gateways' downlinks can be heard too. |
| Meshtastic | The LoRa mesh network on 868 MHz (869.525 MHz and its neighbours, every European preset), 866 MHz (LiteFast and LiteSlow), 433 MHz or any free frequency from 400 to 1000 MHz with the preset of your choice (US 915 MHz band included): nodes (name, hardware, role, battery, position on a map), text messages and telemetry on the default channels, and on channels you add with their key; private messages stay encrypted |
| MeshCore | The LoRa mesh network with repeaters on 869.618 MHz (62.5 kHz, SF7 to SF12) and 869.525 MHz: signed node adverts (name, type, position on a map), the Public channel and the #hashtag channels you add, the route each flood took |
| LoRa APRS | Radio amateurs' APRS beacons over LoRa on 433.775 MHz (SF12) and 434.855 MHz (SF9), heard at once: stations, symbols, comments and weather on a map |
| 406 MHz beacons | COSPAS-SARSAT distress beacons (EPIRB, ELT, PLB), first generation, 406.0 to 406.1 MHz: identity (15 hex), country, protocol, MMSI or aircraft address, GPS position when sent, self-tests marked; checked on a real PLB recording |
| Z-Wave | Home automation on 868.40, 868.42 and 869.85 MHz (R1, R2, R3 at once): networks (home id), nodes, command classes in the clear (switch, battery, sensors…); S0 / S2 encrypted frames counted, never opened |
| SSTV | Slow-scan TV pictures over FM, the ISS on 145.800 MHz or any frequency: VIS header, Robot (12 to 72 in colour, 8 to 36 in black and white), Martin, Scottie, PD (PD120 / PD180 as the ISS uses) and Wraase modes, Doppler followed, slant corrected, pictures saved as PNG |
| Zigbee / 802.15.4 | Zigbee, Thread and other 802.15.4 networks at 2.4 GHz, one channel or all sixteen in turn: PAN IDs, addresses and chip vendors, beacons (joining open or closed), Zigbee network header and clusters when not encrypted Thread (beacons with the network name, 6LoWPAN, MLE commands) and WirelessHART (advertisements, keep-alives, data with priority) are recognised on the same channels. |
| Wi-SUN | The IPv6 mesh of smart meters and street lights on 868 MHz (IEEE 802.15.4g SUN FSK, 50 or 100 kbit/s): every channel of a 1.7 MHz slice at once, PAN advertisements with the network's name, size and routing cost, EAP exchanges, encrypted frames shown as such |
| ANT+ | Sports sensors on 2457 MHz: heart rate and R-R interval, bike power, cadence and speed, footpods, temperature, manufacturer and battery, with the public ANT+ profiles |
| DAB+ | Digital radio in Band III (174–240 MHz): a search through the 38 blocks lists the stations of every multiplex in range (kept for next time), and a station plays (HE-AAC v1/v2 or AAC-LC, decoded by the phone) with its scrolling text and its slideshow pictures; the whole chain (OFDM, frequency and sample-clock correction, Viterbi, Reed-Solomon, superframes) is done in the app and tested against a simulated transmitter; DAB (MP2) stations are listed but not played. An RTL-SDR is enough |
| Listen | Listen to stations: the 2 MHz around a frequency shown as a spectrum and a waterfall that stay on screen, tap or drag to tune, pinch to zoom, and the channel played as **WFM** (broadcast FM, in stereo with the station's RDS: name, radio text, programme type, traffic flags, clock, and its other frequencies to tune with a tap), **NFM** (walkie-talkies, marine), **AM** (aviation, shortwave) or **USB / LSB**, with volume, squelch and presets; a noise blanker removes clicks (engines, electric fences); what you hear can be recorded to a WAV file; **DV** decodes digital voice: DMR, dPMR, NXDN, YSF and P25 phase 1 played (encrypted calls stay silent), D-STAR and M17 calls named (talkgroups, callsigns, text messages) |
| Meteor-M | Weather satellite LRPT images on 137.100 and 137.900 MHz, from the older satellites and from the Meteor-M2-x that transmit with offset QPSK, decoded down to about 2.5 dB per symbol and even with a carrier inside the band |
| PMR446 | The 16 walkie-talkie channels at once: activity (down to some 6 dB over the noise, the radio's own frequency error learnt and corrected), CTCSS tone, listening to analogue channels through a squelch (opening some 3 dB over the noise) with the CTCSS tone filtered out and the level evened out, the voice centred on the walkie-talkie and narrowed to it so that a distant one is still heard (a voice reads some 8 dB weaker than before, about 2.5 times the distance in the open), or following the activity like a scanner, and to DMR446 / dPMR446 voice (AMBE+2 decoded), their call ids |
| POCSAG / FLEX | Pager messages (e*Message France and Germany, BOS, DAPNET or any frequency): every channel of a network at once, 512, 1200 and 2400 bit/s, BCH error correction FLEX pages (1600 to 6400 bit/s) are read on the same channels. |
| Radiosondes | Vaisala RS41 (damaged frames repaired by their Reed-Solomon code; temperature, humidity, pressure and exact model once the sonde has sent its calibration, encrypted RS41-SGM told apart), Meteomodem M10 / M10+ / M20, Graw DFM-06 / 09 / 17 and Horus amateur balloons around 403 and 434 MHz, with landing prediction |
| SSDV | The pictures of high-altitude balloons (434 MHz): FSK RTTY at 300, 600 or 1200 baud found by itself, packets checked by their CRC and repaired by Reed-Solomon, the picture drawn block by block as it comes (a lost packet only leaves its own blocks grey); saved as PNG |
| Sferics | Lightning strikes counted from a quiet slice of the long, medium or short waves: strikes and flashes per minute, the last hour, each strike's strength, mains interference at 100 / 120 Hz left out, and the storm's trend from this one station (coming, overhead, going) |
| TPMS | Tyre pressure sensors of nearby cars on 433.92 MHz (or 315 MHz): pressure, temperature, battery, for Renault, PSA, Toyota, Ford, Hyundai/Kia, BMW/Audi, Porsche, Honda (TRW), Schrader (Opel/GM, Subaru/Nissan/Renault Koleos, BMW) and more |
| VDL Mode 2 | The airliners' digital datalink on 6 channels around 136.9 MHz: ACARS carried digitally, ground stations, link set-ups |
| HFDL | The HF datalink of airliners over the oceans and poles (16 ground stations, 2.9 to 22 MHz): squitters with the frequencies in use, logons, position reports and ACARS messages, decoded at 300 to 1800 bit/s through an adaptive equaliser; saved as text |
| Bluetooth sniffer | Every Bluetooth LE packet on one advertising channel (37, 38 or 39), decoded in the app (1 Mbit/s GFSK, dewhitening, CRC-24): devices with their address kind, name, maker and tracker identification, packets, level and advertising interval; who scans whom (scan requests, which Android never shows) and the connections set up (interval, channels, hop); alerts for pairing pop-up spam from ever new addresses (Apple, Fast Pair, Swift Pair, as a Flipper Zero sends) and floods of new devices. Needs a radio that reaches 2.4 GHz (HackRF, PlutoSDR) |
| Game controllers | Everything through the radio: one line per controller heard, with nothing to choose. Xbox One and Series controllers from their own Wi-Fi frames (802.11a/g and 802.11n OFDM decoded in the app at every rate, HackRF only); PlayStation, Nintendo and other Bluetooth controllers, named when they turn on, pair or answer a search (Bluetooth Classic over 20 channels at once with a HackRF, 4 with a PlutoSDR: sync words, FHS packets checked by their CRC). A HackRF goes round the 27 Xbox channels and Bluetooth more than once a second, and comes back between times to a controller it has found. The buttons pressed show on the line when a controller sends them in the clear, which is rare: these links are normally encrypted, and their buttons cannot be read. The Xbox 360's radio was never documented: its controllers are not recognised |
| Wi-Fi attacks | What the phone's own Wi-Fi cannot show: the 802.11b frames (1 and 2 Mbps, DSSS) of one 2.4 GHz channel are decoded in the app (the phone's channel, 1, 6 and 11 in turn, or all 13) and checked for deauthentication floods (marked forged when their sequence numbers do not follow the access point's beacons), evil twins (the same name with another security), cloned access points (one address, two beacon clocks), Karma traps answering for any name, beacon and authentication floods, and hidden networks whose name a probe response gave away; the networks around are listed with their security and protected management frames. Needs a radio that reaches 2.4 GHz with 5 MHz of bandwidth (HackRF, PlutoSDR) |
| Wireless M-Bus | Water, heat, gas and electricity meters on 868.95 MHz (T1, C1), even when the meter's clock is a little off; readings when not encrypted |
| Looking Glass | The HackRF's own hardware sweep (as hackrf_sweep): up to 6 GHz several times a second, spectrum, waterfall, max hold and the strongest carriers, tap one to listen to it (HackRF only) |
| TETRA | The digital radio of public safety in many countries, of transport, airports and industry (380–470 MHz; in France public safety uses TETRAPOL): the cell's country and network codes, colour code, location area and air encryption, the error rate of its signalling over the last 20 s, call set-ups, short data and traffic slots counted, and the calls in progress from its call control (group or individual, speech or data, clear, air or end-to-end encrypted, timeslot, carrier and frequency, duration, who has the floor shown only as "on air"); voice is never decoded (proprietary ETSI codec, mostly encrypted networks, private correspondence), no identities, no content |
| TETRAPOL | The 8 kbit/s trunked radio of the French police and gendarmerie (Acropol, Rubis): frames found in either polarity, the scrambling constant and band coding worked out from their checks, then the cell (country, system, base station, location area), the group calls a control channel announces with their channel and whether they are clear or encrypted, and every other signalling message by name; voice is counted, never decoded, nothing is decrypted |
| GSM-R | The railway's GSM (921–925 MHz): 0.6 s of the whole band at a time, every carrier's frequency correction and synchronisation bursts found, the broadcast channel equalised and decoded: operator, location area, cell identity, neighbour channels, barred or not; nothing addressed to a train or a phone is read |
| Weather fax | Weather charts from the met offices and navies on HF (DWD, Northwood, NOAA…): start tone, phasing and stop tone, saved as PNG |
| RTTY | Teletype on HF: DWD weather bulletins (50 Bd, 450 Hz) and radio amateurs (45.45 Bd, 170 Hz), the tones found anywhere in the passband |
| NOAA APT | The analogue pictures of NOAA 15, 18 and 19 at 137 MHz, line by line with their sync (the three were switched off in 2025) |
| ProtoView | The pulses of an unknown remote, doorbell or sensor (433, 868, 315 MHz…): timeline, coding guessed (PWM, PPM, Manchester, NRZ), base unit, bits and repeats |
| Wireless mice and keyboards | nRF24 devices (Logitech Unifying, Microsoft…) found on 2.4 GHz by their CRC without knowing their address: kind, channels, and whether Logitech mouse frames are open to MouseJack; nothing sent, no keystroke shown (HackRF only) |
| NAVTEX | Maritime safety broadcasts (518, 490, 4209.5 kHz): navigational and gale warnings, forecasts, search and rescue, message by message from ZCZC to NNNN, damaged characters repaired from their repetition; saved as text |
| CW / PSK31 / MT63 | Text modes of HF: Morse (tone and speed found by themselves), PSK31 (the strongest signal followed, AFC) and MT63 (500, 1000 or 2000 Hz wide, short or long interleave found by itself); JS8 is decoded in the FT8 / WSPR tool |
| HF propagation | Real measurements, no radio needed: the nearest ionosondes (GIRO, through prop.kc2g.com) with their foF2, MUF over 3000 km and F2 height, each HF band from 80 m to 6 m shown open, short hops only (NVIS) or closed from the nearest fresh station, the planetary Kp index (quiet, unsettled, storm with its G scale) and the 10.7 cm solar flux (NOAA SWPC); nothing about the phone is sent |

#### 📡 Transmitting (HackRF only)

The HackRF can also transmit, only when you ask it to and only where it is allowed:

- **Amateur bands** (all three ITU regions together), with your **call sign** and the box confirming you hold an **amateur radio licence**, both in the transmit settings of each tool:
  - **Listen**: hold **Talk** to send the microphone in NFM, AM, USB or LSB (never in WFM); reception pauses while you talk.
  - **APRS**: your own **position beacon** (AX.25, 1200 baud AFSK, FM) with SSID, symbol and comment, once or every 10 to 30 minutes.
  - **SSTV**: a **photo** from the phone, with your call sign written on it, in Robot 36, Martin M1, Scottie S1 or PD120, on 144.500 MHz FM or 14.230 / 7.171 / 3.735 MHz SSB.

Every transmission is checked against these bands before it starts (and again in the radio driver), never goes out through a converter, and each transmitter was checked in tests by the app's own receivers. Transmit gain and the 14 dB amplifier are set in the transmit settings.

Every gain has an **automatic mode**, chosen by default, modelled on [OnAir](https://on-air.dev)'s auto-gain guide: it moves over the radio's whole range (LNA first for the best noise figure, then the VGA in 2 dB steps) to keep the receiver's noise well above the 8-bit converter's own, cuts at once on clipping and climbs back slowly, with a profile per tool (narrow signals, wide channels, ADS-B pulses, broadcast FM that spares the LNA). It was tuned against a simulated HackRF front end in the tests; the values in use are shown under the gain chips.

**Advice**: while a tool holds the radio, a card says what goes wrong: samples lost on the USB link, a radio short of power (under half the samples: powered hub or Y-cable), a phone that can't keep up, frames caught but not decoded.

**PortaPack**: plugged in while it shows Mayhem, the HackRF is put in its HackRF mode by the app, with no button to press (it asks Mayhem over USB, so Mayhem must be recent enough to have the `hackrf` command).

**Range**: each receiver was measured on signals at the edge of reception, as they reach the radio (noise for a given energy per bit, the radio's own frequency error, the sender's clock and filter). The channel is centred on the signal and narrowed to it, tone detectors replace the FM discriminator where the signal allows (FLARM, Wireless M-Bus, radiosondes, POCSAG pagers), ADS-B pulses that straddle two samples are read by a Viterbi decoder, and frames that fail their check are mended from their least certain bits. Depending on the receiver, a signal 2 to 6 dB weaker is decoded (up to twice the distance in the open), and range tests hold each receiver to it.

The decoders work with the **radio alone**: neither the phone's Wi-Fi nor its Bluetooth is used. The SDR page can be browsed without a radio; the tools need a supported one plugged in over USB, except HF propagation. No driver to install: the app talks to the radio itself through Android's USB host support (a USB-C OTG cable is enough; a powered hub helps if the phone cuts the power).

### 🚗 Wi-Fi + Bluetooth: wardriving

**Select the Wi-Fi card** (or Bluetooth): a **+** appears on the other one. Tap it: the two cards slide together into a single tile, with a dock for the pair and **Wardriving** as its featured tool. The unlink button on the tile takes them apart again.

The pair has its own **dashboard**:

- A **coexistence score** out of 100: how well Bluetooth gets on with the Wi-Fi around, and what lowers it (the phone's Wi-Fi on 2.4 GHz, worse while sound goes over Bluetooth, since the two take turns on one antenna; loud networks; busy advertising channels; many devices connected at once), with what to do.
- A **map of the 2.4 GHz band**: the Wi-Fi networks heard, the phone's own in colour, and the three channels Bluetooth LE advertises on (37, 38, 39), each with the Wi-Fi channels lying over it and how busy it is.
- **Devices seen on both radios**: a TV, a printer, a speaker or a car often has a Wi-Fi address (Wi-Fi Direct, hotspot) and a Bluetooth address side by side, from the same maker's block; they are matched into one device. Only fixed Bluetooth addresses can be: phones and watches change theirs.

- A recording dial with the GPS fix, counters for the run and the database, then a compact list of every Wi-Fi network and Bluetooth LE device heard, strongest first: an icon per Wi-Fi protection (open, OWE, WEP, WPA, WPA2, WPA2/3, WPA3, EAP), the device icon for Bluetooth devices identified without doubt, the kind of Bluetooth address (public, static, resolvable, anonymous) and the maker (IEEE OUI register).
- Recording runs in a **foreground service**: it goes on with the screen off and the app closed, until you stop it.
- Everything stays in a database on the phone. **Upload to WiGLE.net** is manual only, with your account's API name and token (never your password). **Export** saves the whole database as a WiGLE CSV file.
- Exclude a full MAC address or a maker prefix (OUI), one by one or by importing a list (and export it): it stays in the list, faded and marked in red, but is never recorded nor sent, and is erased from the database. The list is applied before the first scan of a capture.
- **Hidden cameras**: Wi-Fi networks and Bluetooth devices from camera makers or with camera names, a warm / cold signal to walk to one, and the video ports (RTSP, ONVIF, Hikvision, Dahua, XMEye) of the devices on the Wi-Fi network you are connected to. Clues, not proof: a wired camera sends nothing.
- **Drone detector**: Remote ID (EU / US electronic identification) broadcast over Bluetooth LE (legacy and long range) and Wi-Fi (beacons, Wi-Fi Aware): drone position, height, speed, operator position and id, on a map, with a background engine that keeps listening with the app closed.

### 📤 Exports

Only when you ask, to the location you choose:
- **CSV**: speed test, coverage maps, drive test, censorship test, aircraft, radiosondes, ships, APRS, ACARS, VDL Mode 2, POCSAG, TPMS, ISM sensors, meters, DSC calls, LoRaWAN / Sigfox, Meshtastic and MeshCore packets, LoRa APRS, 406 MHz beacons, Z-Wave, Zigbee, ANT+, handover log, wardriving (WiGLE format);
- **KML**: drive test;
- **PNG**: Meteor-M and SSTV images;
- **Debug log** (Settings, App): a detailed journal of the app, at most 50 MB, to share or save when reporting a bug, or to clear.

The app keeps no copy: nothing is saved without your action.

The debug log stays on the phone until you share or save it.

---

## 🔐 Permissions

| Permission | Why |
| --- | --- |
| Precise location | Wi-Fi scans, cells, GNSS (required by Android) |
| Nearby devices | Bluetooth scanning and connection |
| Phone | Carrier, cells, dual SIM |
| Camera | Augmented reality coverage map (asked only when it starts) |
| NFC | Reading and writing tags and cards (no prompt: Android only asks you to turn NFC on) |
| Notifications | Alerts from the background watches (smart glasses, fake cells and SIM swap, drones) |
| Local network (Android 17) | LAN scan, ping, port scan |
| Network control | Bringing mobile data up for the carrier tests while Wi-Fi stays on (no prompt) |
| Install apps | Built-in updates |

No account, no ads, no trackers. Internet is used for updates, the speed test (Speedtest.net servers by Ookla: your IP address is shared with Ookla and the server's operator), the censorship test, the vulnerability lookups of the devices audit (NVD, product names and versions only), the VPN leak test (Cloudflare, Akamai and whois servers), the carrier tests of the mobile network audit (httpbin.org and Cloudflare, over mobile data: if your carrier adds your phone number to web requests, httpbin.org sees it, as any site opened in plain HTTP would), the firmware lookups of the Bluetooth devices audit (NVD, maker and model only), satellite elements (CelesTrak) and cell tower data. Augmented reality uses "Google Play Services for AR" if installed; otherwise the step counter takes over.

---

## ⚖️ Responsible use

- The SDR transmits **only from the three transmit features above**, on the amateur bands with your call sign and licence. You answer for what you transmit: follow your country's band plan, power and time-on-air limits, and use a suitable antenna or filter, as the HackRF also emits harmonics. Jamming, spoofing (GPS, ADS-B, AIS), distress beacons, broadcast and replaying other people's remotes are not offered and never will be.
- Follow your country's laws on listening to radio frequencies.
- The Wi-Fi security tools (network audit, devices audit, port scan) are meant for **your own networks** or those you are allowed to test: the devices audit tries anonymous logins, as an intruder would. The same goes for the Bluetooth devices audit, which connects to the devices you pick.
- Pager messages (POCSAG) and walkie-talkie conversations (PMR446) are **private correspondence**: in many countries, France included, you may not pass on or use what you hear.
- The NFC bank card reader shows only what any terminal reads without the PIN, never the full number, and keeps nothing. Reading, writing or copying a card you do not own, or a badge you are not allowed to copy, is not what it is for.
- Locking a tag is **permanent**: no phone can write to it again.
- Wardriving records where networks are; once sent to WiGLE.net they are public. Exclude the addresses you do not want there.
- The smart glasses detector says camera-capable glasses are in range, not that they are recording nor who wears them: never harass anyone because of an alert.
- "Nearby trackers" and "Jamming and spoofing" are there to **protect you**, not to track or disrupt others.

---

## 🛠️ Build

```bash
./gradlew :app:assembleDebug        # debug APK
./gradlew :app:testDebugUnitTest    # tests (Robolectric) and screenshots
./gradlew :app:lintDebug            # lint
```

You need a recent JDK and the Android SDK (API 37). The `scripts/` folder fetches the fonts and generates the world map.

### 🌍 Translations

English is the default language (`app/src/main/res/values/strings.xml`); each translation lives in its own folder, such as `values-fr/`. Every text the app shows goes through these files, including plurals.

### 🚀 Publishing a release

1. Update `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Write the tag in `.github/release-version` (e.g. `v1.3`) and the notes in `.github/release-notes/v1.3.md`.
   The notes are in English (that's what GitHub shows), followed by each translation in an HTML comment: `<!-- fr`, the French notes, then `-->`. The app shows the one matching the phone's language, otherwise English.
3. Start the GitHub Actions workflow "Release": by hand (Actions → Release → Run workflow), by pushing a `v*` tag, or by a push that **changes `.github/release-version`** (on **any** branch, not only `main`: only change that file when you mean to publish). It builds the signed APK and creates the release with `AllRadioTools-v1.3.apk` and a compressed copy (`.apk.gz`) that the in-app updater prefers, about 60 % smaller to download. A tag that already exists keeps pointing at its commit: delete the tag first when you publish again.

The workflow needs the `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` secrets. Editing a notes file later updates the published release automatically.

---

## 📜 License

All Radio Tools is free software released under the [GNU General Public License v3.0](LICENSE): you may use, study, share and modify it, provided that derived versions stay under the same license and publish their source code. The decoders ported from OnAir also carry its [additional terms](ADDITIONAL-TERMS.md) under section 7 of the GPL: keep their copyright notices, and the attribution "Based on OnAir by Kristijonas Adomaitis - https://on-air.dev" with a link to its contributors in the program's legal notices (the app's About screen).

---

## 🙏 Thanks

- [OONI](https://ooni.org) for the censorship test's method and its per-country test lists.
- The [NVD](https://nvd.nist.gov) (NIST) and the CISA [Known Exploited Vulnerabilities](https://www.cisa.gov/known-exploited-vulnerabilities-catalog) catalogue for the devices audit.
- [AirGuard](https://github.com/seemoo-lab/AirGuard) (SEEMOO, TU Darmstadt) for tracker detection and the rules that tell a tag near its owner from one following you.
- [rs1729/RS](https://github.com/rs1729/RS) for the radiosonde formats.
- [rtl_433](https://github.com/merbanan/rtl_433) for the tyre pressure and ISM sensor formats.
- [PortaPack Mayhem](https://github.com/portapack-mayhem/mayhem-firmware) (GPL-3.0), whose TETRA channel coding, weather fax, RTTY (Baudot), NOAA APT, ProtoView and nRF24 receivers were ported, and [HackRF](https://github.com/greatscottgadgets/hackrf) (GPL-2.0) for the sweep mode protocol of hackrf_sweep.
- [OnAir](https://on-air.dev) (GPL-3.0-or-later, Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors), whose decoders were ported for ISM sensors, FLARM, Wireless M-Bus, DSC, VDL Mode 2, DECT, DMR / dPMR, Sigfox, Horus, Mode A/C, CubeSat telemetry, 406 MHz beacons, Z-Wave, SSTV, Zigbee / 802.15.4, ANT+, FM stereo and RDS, the GSM / 4G uplink activity meter the ADS-B Comm-B registers, the NAVTEX and HFDL decoders, NXDN, YSF, P25, D-STAR and M17, SSDV (after [fsphil/ssdv](https://github.com/fsphil/ssdv), GPL-3.0), the CW, PSK31, MT63 and JS8 decoders (after fldigi and JS8Call) and the noise blanker, and whose Meteor-M acquisition fixes were adapted (its recording of a real PLB checked the 406 MHz decoder).
- [SoftRF](https://github.com/lyusupov/SoftRF) (GPL-3.0), whose FLARM code (frame CRC, the 2024 protocol's keys and layout) was ported.
- [xone](https://github.com/medusalix/xone) (GPL-2.0) for the facts about the frames of Xbox controllers; none of its code is used.
- The [captures of an Xbox One controller](https://gist.github.com/berkus/bacdd6bdad10ab83c8179a9802998ed3) and its adapter by Alfred Krohmer, and the recordings of 802.11 frames of [openofdm](https://github.com/jhshi/openofdm), which the receiver was checked against.
- [gr-lora_sdr](https://github.com/tapparelj/gr-lora_sdr) (EPFL) for the LoRa receiver.
- [Meshtastic](https://github.com/meshtastic/firmware) (firmware and protobufs, GPL-3.0) and [MeshCore](https://github.com/meshcore-dev/MeshCore) (MIT) for their packet formats; the real MeshCore packets of [meshcore-decoder](https://github.com/michaelhart/meshcore-decoder) and the reference vector of [meshtastic-sniffer](https://github.com/alphafox02/meshtastic-sniffer), against which the decoders were checked.
- [dji_droneid](https://github.com/proto17/dji_droneid) (MIT, © 2022 David Protzman) for the DroneID burst and how it is demodulated, and the paper and [DroneSecurity](https://github.com/RUB-SysSec/DroneSecurity) recordings of Ruhr-Universität Bochum for what it says, against which its reading was checked.
- The recordings and sources of [rtl_433_tests](https://github.com/merbanan/rtl_433_tests), [dumpvdl2](https://github.com/szpajder/dumpvdl2), [multimon-ng](https://github.com/EliasOenal/multimon-ng), [horusdemodlib](https://github.com/projecthorus/horusdemodlib), [DSD-FME](https://github.com/lwvmobile/dsd-fme) and [SatDump](https://github.com/SatDump/SatDump), against which the decoders were checked, and sigidwiki's VDL-M2 recording.
- [mbelib](https://github.com/szechyjs/mbelib) (ISC) for the AMBE+2 and IMBE voice decoders, and [dsd](https://github.com/szechyjs/dsd) (ISC) for the layout of P25 voice frames. AMBE+2 and IMBE are covered by patents in some countries: the code is provided for research and education.
- [librtlsdr](https://github.com/osmocom/rtl-sdr) (osmocom, GPL-2.0-or-later) and [libairspy](https://github.com/airspy/airspyone_host) (BSD-3-Clause) for the RTL-SDR and Airspy drivers, and [libiio](https://github.com/analogdevicesinc/libiio) (LGPL-2.1-or-later) for the PlutoSDR one.
- [WiGLE](https://wigle.net) for the wardriving file format and the upload API.
- Google [GNSS Measurement Tools](https://github.com/google/gps-measurement-tools) for reading the time from the raw GNSS clock.
- The European GNSS Service Centre for the Galileo OSNMA public keys and Merkle tree, the [OSNMA Receiver Guidelines](https://www.euspa.europa.eu/sites/default/files/2024-03/Galileo_OSNMA_Receiver_Guidelines_v1.3.pdf), and [OSNMAlib](https://github.com/Algafix/OSNMA) (EUPL-1.2) with the official OSNMA test vectors, against which the Galileo authentication was checked.
- Roboto Flex, Google Sans Flex and Material Symbols for the interface.

---

## ⭐ Star History

<a href="https://www.star-history.com/?repos=toftmalone%2Fall-radio-tools&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=toftmalone/all-radio-tools&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=toftmalone/all-radio-tools&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=toftmalone/all-radio-tools&type=date&legend=top-left" />
 </picture>
</a>
