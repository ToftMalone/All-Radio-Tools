# 📡 All Radio Tools

**Tout ce qui émet autour de vous, dans une seule application Android.**

All Radio Tools réunit les outils pour explorer le Wi-Fi, le Bluetooth, le réseau mobile, le GNSS, le NFC et, avec un HackRF (ou un RTL-SDR, un Airspy ou un PlutoSDR), les ondes radio : avions, planeurs, ballons-sondes, navires, drones, satellites, talkies-walkies, capteurs et compteurs. Et aussi les badges NFC et les cartes sans contact.

> 🌍 Application disponible en 22 langues (elle suit la langue du téléphone), écrite en Kotlin avec Jetpack Compose et Material 3.
>
> 🇬🇧 [English version](README.md)

---

## 📲 Installer

1. Téléchargez le dernier `AllRadioTools-vX.Y.apk` depuis la page [Releases](https://github.com/ToftMalone/All-Radio-Tools/releases).
2. Autorisez l'installation depuis cette source quand Android le demande.
3. Les mises à jour suivantes sont proposées **dans l'application** : elle compare sa version à la dernière release GitHub.

**Prérequis :** Android 12 ou plus (API 31). L'application vise Android 17.

---

## 🧰 Les outils

L'écran d'accueil propose six réseaux. Chacun a son tableau de bord, son outil principal dans le dock flottant et une page « Outils ». La recherche en haut trouve n'importe quel outil par son nom, un mot de tous les jours (voiture, orage, sonnette, avion…), un protocole (P25, D-STAR, DMR…) ou une fréquence, et signale ceux que la radio branchée ne peut pas utiliser.

### 📶 Wi-Fi

La page Outils les range en quatre groupes : Analyse, Réseau local, Internet et Sécurité.

Le **tableau de bord donne des conseils** sur le réseau auquel vous êtes connecté, d'après le scan, trois à la fois et les plus urgents d'abord : protection ouverte, WEP, ancien WPA ou TKIP, WPS activé, trames de gestion non protégées, 5 GHz de la box bien reçu alors que le téléphone reste en 2,4 GHz, borne plus proche du même réseau, canal encombré, canal 2,4 GHz entre 1, 6 et 11, 40 MHz en 2,4 GHz au milieu des voisins, et canal radar (DFS), ou box qui vient d'en partir. Chacun peut être masqué.

| Outil | À quoi ça sert |
| --- | --- |
| Scanner Wi-Fi | Réseaux alentour, canaux, occupation, points d'accès du réseau connecté |
| Carte de couverture | On marche, la carte se dessine : en **réalité augmentée** (ARCore, capteur ToF quand il existe) le sol se colore sous vos pas comme dans WiFiman ; sans ARCore, un podomètre et la boussole tracent le parcours |
| Distance Wi-Fi (RTT) | Distance aux points d'accès compatibles 802.11mc (FTM), au mètre près, sans s'y connecter |
| Wi-Fi Direct | Appareils Wi-Fi Direct à proximité |
| Wi-Fi Aware | Ce que gère le Wi-Fi Aware (NAN) du téléphone, et les téléphones à proximité qui ont l'outil ouvert, avec leur distance par Wi-Fi RTT ; un coucou pour tester le lien |
| Appareils du LAN | Découvrir les appareils de votre réseau, ou d'un autre réseau privé que vous tapez (par exemple derrière un second routeur). Assez patient pour un téléphone en veille sur le Wi-Fi : quatre pings sur dix secondes, des connexions qui attendent cinq secondes, et trois vagues ARP de plus sur vingt secondes pour l'appareil qui a manqué les premières requêtes ; une fois fini, le réseau reste écouté trois minutes et les appareils qui se réveillent apparaissent au fur et à mesure ; les appareils sont aussi interrogés par mDNS (avec leur nom : « iPhone de Léa », « TV du salon »), SSDP, WS-Discovery et NetBIOS (noms Windows), et ce qu'ils disent d'eux-mêmes sur le réseau (mDNS, SSDP, WS-Discovery, LLMNR) est écouté. Seule une réponse d'un appareil compte : une adresse qui n'a répondu qu'à l'ARP est signalée comme telle, car une box qui répond à l'ARP pour d'autres donne la même chose (l'audit des appareils la vérifie aussi) ; réseaux jusqu'à un /20 |
| Scan de ports | Ports TCP courants d'un appareil |
| Test de débit | Comme l'app Speedtest.net : le plus rapide des serveurs Ookla les plus proches est choisi tout seul, puis la ligne tourne à pleine vitesse 10 secondes dans chaque sens sur **six connexions en parallèle**. Latence, gigue, latence sous charge et export CSV |
| Ping, Traceroute, DNS | Les classiques du diagnostic réseau. Le traceroute dit aussi ce que montre le chemin : deux box à la suite (double NAT), adresse publique partagée par l'opérateur (CGNAT), pas d'IPv6, et paquets limités sous 1500 octets (le plus grand qui passe entier est mesuré), avec ce que cela change pour les jeux et les appels |
| Whois | Propriétaire d'un domaine ou d'une adresse IP |
| Test de censure | Comme OONI Probe : les sites, messageries, Tor et VPN sont-ils bloqués sur le réseau actuel, et où (DNS, adresse IP, TLS/SNI, interception) ; la liste OONI d'un pays peut être ajoutée. Rien n'est envoyé à OONI |
| Audit du réseau Wi-Fi | Une note sur 100 et, pour chaque risque, ce qu'il faut faire. **Chiffrement** : ouvert, WEP, WPA1, TKIP, transition WPA2/WPA3, WPS, trames de gestion protégées, nom de réseau d'usine, réseau masqué, matériel ancien. **Faux points d'accès** : le même nom diffusé ouvert ou moins protégé, par un autre fabricant ou avec une adresse logicielle. **Homme du milieu** : premier routeur sur le chemin, DHCP pirate, routeurs IPv6 en trop, réponses DNS réécrites (un nom qui ne peut pas exister, des adresses connues), HTTPS intercepté, DNS chiffré ; surveillé de nouveau toutes les 15 s tant que la page est ouverte. **Box** : Telnet, administration en HTTP, UPnP et les ports qu'il a ouverts vers Internet, portail captif. Export en rapport PDF |
| Audit des réseaux Wi-Fi inconnus | Tous les réseaux alentour, **sans s'y connecter** : seul ce que chaque point d'accès diffuse à tous est lu (rien n'est envoyé, aucun mot de passe essayé). Par réseau, une note sur 100 et ce qui a été trouvé : chiffrement (ouvert, WEP, WPA1, TKIP, WPA2, WPA3, Entreprise), trames de gestion protégées, WPS (activé, version 1.0 avec code PIN, non configuré, bloqué, par bouton seulement), le fabricant, le modèle et le numéro de série que livre le WPS, **failles connues du modèle de la box** (NVD), nom d'usine, matériel ancien, réseaux masqués, objets connectés en mode configuration, partages de connexion de téléphones et noms qui trahissent une personne ou un appartement, Wi-Fi publics. Un résumé du quartier en pourcentages, des filtres et un tri, et un rapport PDF |
| Audit des appareils connectés | Trouve les appareils du réseau (et continue de chercher pendant qu'il les vérifie, pour ceux qui se réveillent), vérifie les 65 535 ports TCP de chacun (des centaines à la fois, une à deux minutes par appareil) et reconnaît le logiciel et la version derrière les ports ouverts (bannières SSH, FTP, SMTP et web, MySQL, dnsmasq, SNMP, descriptions UPnP). Signale ce qui est risqué (Telnet, SMB 1, VNC sans mot de passe, débogage Android, API Docker…) et **tente ce que ferait un intrus**, en s'arrêtant dès qu'il a la réponse : connexions anonymes sur FTP, Redis, MQTT, Memcached et SNMP, communauté SNMP « private », 3 mots de passe d'usine au plus sur Telnet, SSH, FTP et les pages web, panneaux domotiques laissés sans mot de passe (Tasmota, ESPHome, Shelly, OctoPrint, Node-RED, Home Assistant), flux de caméras (RTSP) visibles sans mot de passe, test EternalBlue (MS17-010) sur le partage de fichiers Windows, chiffrements export et renégociation en TLS, certificats expirés, clés trop courtes et signatures MD5/SHA-1. Liste aussi les ports que la box a ouverts vers chaque appareil par UPnP. Rien de ce qui est trouvé n'est jamais utilisé. Les vulnérabilités connues viennent de la **NVD** (NIST), avec leur gravité, leur exploitation active (CISA) et la version qui les corrige ; seuls les noms et versions des logiciels sont envoyés. Chacune est **confirmée** quand une poignée de main sans danger la montre sur l'appareil (algorithmes SSH : Terrapin, CBC ; TLS : SSL 3.0, TLS 1.0/1.1, 3DES, RC4), **à vérifier** quand seule sa version le dit, et mise de côté quand elle demande un accès local, touche un outil client ou a été écartée. Le firmware de la box et des appareils qui se décrivent (UPnP) est aussi recherché, ses failles à vérifier puisque sa version ne peut pas être lue. Export en rapport PDF |
| Test de fuites VPN | Avec un VPN actif : l'adresse et le pays vus sur Internet, le DNS résolu hors du VPN, l'IPv6 qui sort avec la vraie adresse et les apps capables de contourner le VPN, avec les réglages Android qui ferment chaque fuite |

Les outils Internet (test de débit, ping, traceroute, DNS, whois, test de censure) et le scan de ports sont **disponibles uniquement en Wi-Fi** : quand le téléphone n'est pas connecté au Wi-Fi, ils sont grisés et le disent.

### 🔵 Bluetooth

Quand un appareil est connecté, le tableau de bord prévient si le Bluetooth risque de saccader : Wi-Fi du téléphone en 2,4 GHz (les deux se relaient sur une même antenne), ou nombreux réseaux 2,4 GHz puissants alentour.

| Outil | À quoi ça sert |
| --- | --- |
| Scanner BLE | Appareils à proximité avec filtres et identification (fabricant, modèle, services) |
| Appareil BLE | Exploration GATT d'un appareil |
| Chaud/Froid | Retrouver un appareil au signal |
| Traqueurs à proximité | Les traqueurs entendus en ce moment (AirTag, accessoires Localiser, AirPods, tags Google, Galaxy SmartTag, Tile, Chipolo, Pebblebee), en direct, chacun avec son **dessin fidèle à l'objet**, sa distance approximative et s'il est loin de son propriétaire, avec « faire sonner » pour les AirTag, AirPods et tags Localiser de Google (SmartTag et Tile ne sonnent que pour leur propriétaire) et Chaud/Froid pour le retrouver |
| Audit des appareils Bluetooth | Se connecte aux appareils que vous choisissez et montre ce qu'un inconnu à portée peut faire sans appairage : valeurs lues, réglages acceptés (testés en renvoyant la valeur déjà présente, donc rien ne change), services de mise à jour du firmware (Nordic DFU, TI OAD, Silicon Labs, Telink, Realtek, Dialog, mcumgr) et liaisons série ouverts à tous, données de santé, numéros de série, claviers qui répondent avant l'appairage, adresses fixes, puces aux failles publiées (SweynTooth) et failles du firmware tirées de la NVD, chacune **confirmée** ou **à vérifier**, avec quoi faire. Export en rapport PDF |
| Fuites d'identité | Ce que le Bluetooth dévoile des personnes, lu sans connexion : prénoms dans les noms d'appareils (« AirPods de Thomas », « Thomas's iPhone »), adresses fixes et morceaux de numéro de série qui permettent de suivre un appareil, ce qu'un iPhone dit de son utilisateur (écran, appel, voiture), les empreintes du numéro et de l'e-mail envoyées par AirDrop et le partage de mot de passe Wi-Fi, mesures diffusées en clair ; appareils Bluetooth classique qui répondent à toute recherche (kits voiture, enceintes, téléphones restés visibles) avec leur nom et leur adresse fixe ; seulement ce qui est à proximité (vos appareils appairés aussi quand ils y sont), avec comment corriger chacun |
| Partages à proximité | Les appareils qui partagent avec **AirDrop** ou **Quick Share**, et ceux qui sont prêts à recevoir : nom et type quand ils sont visibles par tous, signal, et une touche pour en chercher un avec Chaud/Froid. Les récepteurs Quick Share de votre réseau Wi-Fi aussi. Écoute seule : rien n'est envoyé, personne n'est prévenu, et les empreintes de numéro et d'e-mail diffusées par AirDrop ne sont pas affichées |
| Lunettes connectées | Les lunettes à caméra à proximité : Ray-Ban Meta et Oakley Meta (Luxottica 0x0D53), Snap Spectacles (0x03C2, service 0xFE45), lunettes Meta ou casques Quest (0x058E, 0x01AB, services 0xFD5F, 0xFEB7, 0xFEB8), lunettes à base HeyCyan (Nilox…), Vuzix, et les lunettes à simple affichage (Even Realities) mises à part. Chaque détection montre ses indices, une confiance et une distance approximative ; une distance d'alerte (proche, pièce, loin) et une **veille en arrière-plan** qui alerte app fermée |
| Balises | iBeacon, Eddystone, AltBeacon |
| Auracast | Diffusions LE Audio à proximité (TV, aéroports, salles de sport, salles de réunion) : nom, qualité, ouverte ou avec mot de passe |
| Batterie des écouteurs | AirPods et Beats : gauche, droite, boîtier |

### 📱 Réseau mobile

| Outil | À quoi ça sert |
| --- | --- |
| Cellule de service | Identifiants et mesures de la cellule connectée (LTE, NR) |
| Cellules voisines | Cellules détectées par le modem |
| Journal de handover | Changements de cellule en trajet, lancé à la main, export CSV |
| Drive test | La cellule de service, sa technologie et son signal le long d'un trajet, sur une carte, avec export KML et CSV |
| Carte de couverture mobile | Le signal 4G et 5G pièce par pièce, comme la carte de couverture Wi-Fi, et les cellules traversées |
| Carte des antennes | Antennes de votre opérateur, d'après les données ouvertes de l'ANFR |
| Test de débit, Ping, Traceroute, DNS, Whois, Test de censure | Les mêmes outils qu'en Wi-Fi, **disponibles uniquement avec les données mobiles** : tant que le Wi-Fi est connecté, ou que les données mobiles sont coupées, ils sont grisés et le disent |
| Audit du réseau mobile | Une note sur 100 et, pour chaque risque, quoi faire. **Connexion** : ce que protège la technologie actuelle (de la 2G, où le réseau ne prouve même pas qui il est, à la 5G autonome, qui cache votre identité), retours en 2G, itinérance, femtocellules. **Surveillance** : active ou non, et ce qu'elle a vu. **Opérateur indiscret**, par les données mobiles même en Wi-Fi : votre numéro ajouté aux requêtes web (enrichissement d'en-têtes), proxys, images recompressées, réponses DNS réécrites, HTTPS intercepté, DNS privé, adresse partagée. Export en rapport PDF |
| Détecteur de fausses antennes | Surveille le réseau, même app fermée, pour repérer les signes d'un IMSI-catcher : 2G forcée, codes de réseau de test, codes de zone incohérents, cellules sans voisines, nouvelles cellules anormalement fortes, aucune antenne ANFR correspondante à proximité. Prévient aussi d'un **SIM swap** (le réseau refuse la SIM, ou la ligne est coupée alors que les antennes autour sont bien reçues), d'une SIM retirée ou changée et d'un **brouilleur** (le bruit radio bondit alors que la cellule garde son niveau, GNSS compris), et relève les femtocellules |

### 🛰️ GNSS

| Outil | À quoi ça sert |
| --- | --- |
| Ciel GNSS | Sky plot, et un globe centré sur vous : le point de la Terre que survole chaque satellite (à 20 000 km d'altitude, ceux au-dessus du Texas ou de l'Inde sont visibles depuis la France) et le cercle au-delà duquel aucun n'est visible, à zoomer à deux doigts ou d'un double appui ; prédiction des passages |
| Altitude | Altitude GNSS face au baromètre : baromètre calé sur les satellites, dispersion du GNSS, pression au niveau de la mer, montée et descente (D+ / D−), hauteur au-dessus de l'ellipsoïde et du géoïde |
| Comparer les positions | GNSS, réseau et position fusionnée |
| Horloge atomique | Heure UTC des satellites à la milliseconde, avance ou retard du téléphone, semaine GPS, secondes intercalaires, dérive du quartz |
| Boussole et cap GNSS | Compare la boussole (corrigée de la déclinaison) au cap des satellites en marchant |
| Masque du ciel | Où le ciel est caché par les immeubles ou les arbres, d'après les satellites présents mais muets |
| Authentification Galileo | Vérifie avec **OSNMA** que les données des satellites viennent bien de Galileo : clé publique vérifiée par l'arbre de Merkle de Galileo, signature ECDSA de la clé racine du jour, chaîne de clés TESLA dévoilées toutes les 30 s, puis tags sur l'orbite, l'horloge et l'heure de chaque satellite ; prévient quand des données échouent (leurre) et quand l'horloge du téléphone est trop décalée |
| Brouillage et leurrage | 8 indices surveillés en continu (force des signaux, AGC, satellites perdus, signaux trop semblables, sauts, accord avec le réseau, heure, position simulée) ; un ciel masqué (intérieur, tunnel) est distingué d'un brouilleur quand le téléphone donne son AGC |

### 📲 NFC

| Outil | Contenu |
| --- | --- |
| Lecteur de badge | Puce, mémoire, contenu et identité de n'importe quel badge ou carte (lien, texte, contact, Wi-Fi, position, application… en NDEF), lisible ou verrouillé, et ce que le téléphone gère lui-même (lecteur, émulation de carte, élément sécurisé) |
| Écrire un badge | Lien, Wi-Fi, contact, texte, position, téléphone, SMS, e-mail, application : chaque badge posé sur le téléphone tant que l'écriture est armée reçoit le contenu |
| Copier un badge | Le contenu NDEF d'un badge sur un autre (pas l'identifiant, ni la mémoire protégée) |
| Téléphone en tag | Le téléphone se comporte comme un badge NFC (émulation de carte) : touchez un autre téléphone pour lui donner un réseau Wi-Fi, un contact, un lien, un texte, une position… Les iPhone ouvrent les liens, numéros de téléphone, SMS et e-mails. Lecture seule, et uniquement tant que la page est ouverte |
| Effacer ou verrouiller | Vider un badge, ou le passer en lecture seule pour toujours (demande une confirmation : c'est irréversible) |
| Carte bancaire | Ce que votre carte sans contact dit à n'importe quel terminal, sans le code : réseau, application, date d'expiration, pays, devise et derniers paiements. Le numéro complet n'est jamais affiché ni conservé |
| Mémoire | Chaque page et chaque secteur que le badge laisse lire ; les secteurs MIFARE Classic ne sont ouverts qu'avec les clés par défaut publiques des fabricants |
| Antenne et fiabilité | Faire glisser un badge sur le téléphone pour trouver où est son antenne, et mesurer la fiabilité de la liaison à mesure qu'il s'éloigne |

Rien n'est conservé une fois l'application fermée.

### 📻 SDR (HackRF et autres)

Une bonne partie des décodeurs SDR sont portés d'[OnAir](https://on-air.dev), de Kristijonas Adomaitis et des [contributeurs d'OnAir](https://github.com/adswill/OnAir-SDR/blob/main/CONTRIBUTORS.md) (GPL-3.0-or-later) : capteurs ISM, FLARM, Wireless M-Bus, ASN, VDL Mode 2, DECT, DMR / dPMR, Sigfox, Horus, Mode A/C, CubeSat, balises 406 MHz, Z-Wave, SSTV, Zigbee, ANT+, stéréo FM et RDS, détecteur d'émissions GSM / 4G, registres Comm-B de l'ADS-B, NAVTEX, HFDL, NXDN, YSF, P25, D-STAR, M17, SSDV, FLEX, Wi-SUN, Thread, WirelessHART, TETRAPOL, Iridium, GSM-R, détecteur d'éclairs et modes texte CW, PSK31, MT63 et JS8. TETRA, le fax météo, le RTTY, NOAA APT, ProtoView et le détecteur nRF24 viennent du firmware [PortaPack Mayhem](https://github.com/portapack-mayhem/mayhem-firmware) (GPL-3.0).

> **Autres radios que le HackRF (nouveau, non testé sur du vrai matériel) :** les outils SDR acceptent aussi une clé **RTL-SDR** (tuner R820T / R820T2 / R828D, de 24 à 1766 MHz, ou FC0012, de 22 à 948 MHz, jusqu'à environ 3 MS/s), un **Airspy** (R2 ou Mini, de 24 à 1750 MHz, utilisé à 2,5 ou 3 MS/s puis rééchantillonné) et un **ADALM-Pluto / PlutoSDR** (de 70 MHz à 6 GHz, par son câble USB, rééchantillonné depuis 2,1 MS/s ou plus). Un outil dont la fréquence ou le taux d'échantillonnage dépasse ce que la radio branchée sait faire le dit au lieu de démarrer : les outils 2,4 GHz et 5,8 GHz (Zigbee, ANT+, drones, FPV) et ceux à 4 MS/s demandent un HackRF (ou un Pluto pour le 4 MS/s). Les pilotes ont été écrits d'après les bibliothèques open source et testés uniquement sur un bus USB simulé. Les radios SDRplay ne sont pas prises en charge : leur pilote est propriétaire.

| Outil | Contenu |
| --- | --- |
| Analyseur de spectre | Spectre et chute d'eau, de 1 MHz à 6 GHz ; un toucher place le marqueur au milieu du signal sous le doigt. La loupe dit ce qu'est un signal, parmi environ 150 types : elle l'écoute un moment, mesure sa modulation, son débit de symboles, ses tonalités, son intervalle de garde et ses rafales, puis lui applique les décodeurs de l'app (DMR, TETRA, GSM, LoRa, ADS-B, AIS, POCSAG, DAB, Zigbee, radiosondes…) : décodé, le type est confirmé, sinon c'est une supposition avec sa probabilité |
| Chasse aux émetteurs | Balaye jusqu'à 6 GHz (ou une partie : 30 MHz – 1 GHz, micros 380–470 MHz, mobile, 2,4 GHz, vidéo 5,8 GHz), apprend ce qui est sur l'air, puis signale tout nouvel émetteur : une porteuse qui reste (micro espion, traqueur, liaison de caméra) ou des rafales captées au passage (télécommande appuyée, talkie-walkie qui émet) ; touchez-en un pour l'écouter, ou pour le localiser ; une porteuse DMR ou TETRA continue est nommée une fois prouvée par ses motifs de synchro ou ses séquences d'apprentissage |
| Localiser un émetteur | Marchez avec la radio sur un canal (de 5 kHz à 1 MHz de large, gain fixe) : chaque position GPS reçoit le niveau le plus fort de la seconde écoulée (les rafales comme une télécommande comptent aussi), placé sur la carte du bleu au rouge, et dès une douzaine de mesures la position de l'émetteur est calculée d'après la baisse du niveau avec la distance (modèle d'affaiblissement ajusté aux mesures), avec un cercle d'incertitude et « plus loin dans cette direction » quand le niveau monte encore au bord du parcours ; avec une antenne directive, des relèvements pris en faisant un tour complet sont croisés à la place. Mesures exportables en CSV |
| ACARS | Messagerie des avions de ligne sur les 3 canaux européens, 131 MHz |
| ADS-B | Carte des avions sur 1090 MHz, avec les anciennes réponses Mode A/C (squawk, altitude), ce que l'équipage a affiché (altitude et cap sélectionnés, QNH, modes du pilote automatique) et les réponses des avions aux radars (Comm-B : vitesses, Mach, inclinaison, vent et température extérieure quand ils sont envoyés) |
| AIS | Carte des navires sur 162 MHz |
| APRS | Balises radioamateurs sur 144,800 MHz |
| Ballons-sondes | Vaisala RS41 (trames abîmées réparées par leur code Reed-Solomon ; température, humidité, pression et modèle exact une fois l'étalonnage de la sonde reçu, RS41-SGM chiffrées reconnues), Meteomodem M10 / M10+ / M20, Graw DFM-06 / 09 / 17 et ballons amateurs Horus vers 403 et 434 MHz, avec prédiction d'atterrissage |
| SSDV | Les images des ballons stratosphériques (434 MHz) : FSK RTTY à 300, 600 ou 1200 bauds trouvé tout seul, paquets vérifiés par leur CRC et réparés par Reed-Solomon, l'image dessinée bloc par bloc au fil des paquets (un paquet perdu ne laisse grisés que ses propres blocs) ; enregistrement en PNG |
| Sferics | Les éclairs comptés sur une tranche calme des grandes, moyennes ou petites ondes : décharges et éclairs par minute, la dernière heure, la force de chaque décharge, parasites secteur à 100 / 120 Hz écartés, et la tendance de l'orage vue de cette seule station (il approche, il est au-dessus, il s'éloigne) |
| Capteurs ISM | Stations météo, thermomètres, compteurs d'énergie, détecteurs d'ouverture, télécommandes sur 433, 868, 315, 345 et 915 MHz (environ 45 familles, dont Auriol de Lidl, Oregon Scientific, Hideki, Ecowitt, Davis Vantage et les stations Emax W6 vendues par Otio, TechniSat, Optex ou LaCrosse), télécommandes de portails et de garages KeeLoq et Security+ 2.0 (bouton et code tournant affichés, jamais rejoués), io-homecontrol (Velux, Somfy io) |
| CubeSat | Télémesure AX.25 des satellites amateurs et de l'ISS (AFSK 1200, G3RUH 9600), prochains passages et correction Doppler automatique |
| Iridium | Le réseau de téléphones satellites à 1,6 GHz (2 MHz en haut de la bande) : salves DQPSK repérées, démodulées et vérifiées par leurs codes BCH ; les alertes d'appel donnent le numéro, le faisceau, la position et l'altitude de chaque satellite, les trames de diffusion l'heure du réseau, les trames de pager de courts messages ; les créneaux de voix et de données sont seulement comptés, qui est appelé n'est pas affiché |
| DECT | Bases de téléphones sans fil (1880–1900 MHz) : identité, porteuses, intervalles ; la voix n'est jamais touchée |
| DSC (ASN) | Appels sélectifs numériques maritimes sur le canal VHF 70 : alertes de détresse, appels de sécurité et de routine, positions |
| Drones | Dans une seule liste, les drones DJI (liaison vidéo à 2,4, 5,2 et 5,8 GHz ; DroneID à 2,4 et 5,8 GHz, lu quand il n'est pas chiffré : modèle, numéro de série, position, hauteur, vitesse, pilote) et leurs radiocommandes, la vidéo FPV analogique et les autres radiocommandes (ExpressLRS, Crossfire, FrSky, FlySky, Spektrum) |
| FLARM | Planeurs et aviation légère sur 868 MHz (ancien protocole et celui de 2024), positions autour de vous ; les aéronefs qui refusent le suivi sont seulement comptés |
| Émissions GSM / 4G | Téléphones, traceurs à carte SIM et micros GSM qui émettent tout près : les bandes montantes de 700 à 2600 MHz balayées quelques MHz à la fois, leurs salves comptées au-dessus du bruit de fond (217 par seconde pour un appel GSM), plus fortes quand l'émetteur est plus proche ; rien n'est décodé, et mieux vaut mettre le téléphone lui-même en mode avion (au-delà de 1766 MHz, il faut un HackRF ou un PlutoSDR) |
| LoRaWAN / Sigfox | Objets connectés sur 868 MHz : en-têtes LoRaWAN (adresse, réseau nommé d'après la table NetID de la LoRa Alliance, compteur) de SF7 à SF12, avec une option pour écouter les huit canaux montants EU868 à la fois, et messages Sigfox Les commandes MAC de LoRaWAN 1.0 sont lues en clair (niveau de batterie et marge de liaison des objets, ADR, canaux), et les liaisons descendantes des passerelles peuvent être captées aussi. |
| Meshtastic | Le réseau maillé LoRa sur 868 MHz (869,525 MHz et ses voisins, tous les préréglages européens), 866 MHz (LiteFast et LiteSlow), 433 MHz ou toute fréquence libre de 400 à 1000 MHz avec le préréglage de votre choix (bande américaine 915 MHz comprise) : nœuds (nom, matériel, rôle, batterie, position sur une carte), messages et télémétrie sur les canaux par défaut, et sur les canaux que vous ajoutez avec leur clé ; les messages privés restent chiffrés |
| MeshCore | Le réseau maillé LoRa à répéteurs sur 869,618 MHz (62,5 kHz, SF7 à SF12) et 869,525 MHz : annonces signées des nœuds (nom, type, position sur une carte), le canal Public et les canaux #hashtag que vous ajoutez, la route de chaque inondation |
| LoRa APRS | Les balises APRS des radioamateurs en LoRa sur 433,775 MHz (SF12) et 434,855 MHz (SF9), écoutées en même temps : stations, symboles, commentaires et météo sur une carte |
| Balises 406 MHz | Balises de détresse COSPAS-SARSAT (EPIRB, ELT, PLB), première génération, de 406,0 à 406,1 MHz : identité (15 hexa), pays, protocole, MMSI ou adresse d'aéronef, position GPS quand elle est envoyée, auto-tests signalés ; vérifié sur un vrai enregistrement de PLB |
| Z-Wave | La domotique sur 868,40, 868,42 et 869,85 MHz (R1, R2, R3 en même temps) : réseaux (home id), nœuds, classes de commande en clair (interrupteur, batterie, capteurs…) ; trames chiffrées S0 / S2 comptées, jamais ouvertes |
| SSTV | Images de télévision à balayage lent en FM, l'ISS sur 145,800 MHz ou toute fréquence : en-tête VIS, modes Robot (12 à 72 en couleur, 8 à 36 en noir et blanc), Martin, Scottie, PD (PD120 / PD180 comme l'ISS) et Wraase, Doppler suivi, inclinaison corrigée, images enregistrées en PNG |
| Zigbee / 802.15.4 | Les réseaux Zigbee, Thread et 802.15.4 à 2,4 GHz, un canal ou les seize à tour de rôle : PAN ID, adresses et fabricants des puces, balises (ajout ouvert ou fermé), en-tête réseau Zigbee et clusters quand ils ne sont pas chiffrés Thread (balises avec le nom du réseau, 6LoWPAN, commandes MLE) et WirelessHART (annonces, keep-alive, données avec leur priorité) sont reconnus sur les mêmes canaux. |
| Wi-SUN | Le maillage IPv6 des compteurs communicants et de l'éclairage public sur 868 MHz (IEEE 802.15.4g SUN FSK, 50 ou 100 kbit/s) : tous les canaux d'une tranche de 1,7 MHz à la fois, annonces PAN avec le nom du réseau, sa taille et son coût de routage, échanges EAP, trames chiffrées affichées comme telles |
| ANT+ | Les capteurs sportifs sur 2457 MHz : fréquence cardiaque et intervalle R-R, puissance, cadence et vitesse vélo, capteurs de foulée, température, fabricant et batterie, avec les profils publics ANT+ |
| DAB+ | La radio numérique de la bande III (174–240 MHz) : une recherche dans les 38 blocs liste les stations de chaque multiplex à portée (gardées pour la prochaine fois), et une station se joue (HE-AAC v1/v2 ou AAC-LC, décodé par le téléphone) avec son texte défilant et les images de son diaporama ; toute la chaîne (OFDM, correction de fréquence et d'horloge, Viterbi, Reed-Solomon, supertrames) est faite dans l'appli et testée contre un émetteur simulé ; les stations DAB (MP2) sont listées mais pas jouées. Une clé RTL-SDR suffit |
| Écoute | Écouter des stations : les 2 MHz autour d'une fréquence en spectre et en cascade, toujours visibles, on touche ou on glisse pour accorder, on pince pour zoomer, et le canal est joué en **WFM** (radio FM, en stéréo avec le RDS de la station : nom, texte, type de programme, infos trafic, horloge, et ses autres fréquences à toucher pour s'y caler), **NFM** (talkies-walkies, marine), **AM** (aviation, ondes courtes) ou **USB / LSB**, avec volume, squelch et stations prédéfinies ; un suppresseur de parasites efface les claquements (moteurs, clôtures électriques) ; ce que vous entendez s'enregistre dans un fichier WAV ; **DV** décode la voix numérique : DMR, dPMR, NXDN, YSF et P25 phase 1 écoutés (les appels chiffrés restent muets), appels D-STAR et M17 nommés (groupes, indicatifs, messages texte) |
| Meteor-M | Images LRPT des satellites météo sur 137,100 et 137,900 MHz, des anciens satellites comme des Meteor-M2-x qui émettent en QPSK décalé, décodées jusqu'à environ 2,5 dB par symbole, même avec une porteuse dans la bande |
| PMR446 | Les 16 canaux de talkies-walkies à la fois : activité (dès 6 dB environ au-dessus du bruit, l'erreur de fréquence de la radio apprise et corrigée), tonalité CTCSS, écoute des canaux analogiques avec squelch (ouvert à partir d'environ 3 dB au-dessus du bruit), tonalité CTCSS filtrée et niveau égalisé, la voix centrée sur le talkie-walkie et resserrée autour de lui pour entendre un talkie éloigné (une voix reste lisible avec un signal environ 8 dB plus faible qu'avant, soit environ 2,5 fois la distance en terrain dégagé), ou en suivant l'activité comme un scanner, et de la voix DMR446 / dPMR446 (décodage AMBE+2), identifiants des appels |
| POCSAG / FLEX | Messages de pagers (e*Message France et Allemagne, BOS, DAPNET ou n'importe quelle fréquence) : tous les canaux d'un réseau à la fois, 512, 1200 et 2400 bit/s, correction d'erreurs BCH Les pages FLEX (1600 à 6400 bit/s) sont lues sur les mêmes canaux. |
| TPMS | Capteurs de pression des pneus des voitures alentour sur 433,92 MHz (ou 315 MHz) : pression, température, pile, pour Renault, PSA, Toyota, Ford, Hyundai/Kia, BMW/Audi, Porsche, Honda (TRW), Schrader (Opel/GM, Subaru/Nissan/Renault Koleos, BMW) et d'autres |
| VDL Mode 2 | Liaison de données numérique des avions de ligne sur 6 canaux vers 136,9 MHz : ACARS numérique, stations sol, ouvertures de liaison |
| HFDL | La liaison de données HF des avions au-dessus des océans et des pôles (16 stations au sol, de 2,9 à 22 MHz) : squitters avec les fréquences utilisées, connexions, rapports de position et messages ACARS, décodés de 300 à 1800 bit/s grâce à un égaliseur adaptatif ; enregistrement en texte |
| Renifleur Bluetooth | Chaque paquet Bluetooth LE d'un canal d'annonce (37, 38 ou 39), décodé dans l'app (GFSK à 1 Mbit/s, désembrouillage, CRC-24) : appareils avec leur type d'adresse, nom, fabricant et identification des traqueurs, paquets, niveau et intervalle d'annonce ; qui scanne qui (demandes de scan, qu'Android ne montre jamais) et les connexions établies (intervalle, canaux, saut) ; alertes en cas de spam de fenêtres d'appairage depuis des adresses sans cesse nouvelles (Apple, Fast Pair, Swift Pair, comme un Flipper Zero) et d'inondation de nouveaux appareils. Il faut une radio qui monte à 2,4 GHz (HackRF, PlutoSDR) |
| Manettes de jeu | Tout passe par la radio : une ligne par manette captée, sans rien à choisir. Manettes Xbox One et Series d'après leurs propres trames Wi-Fi (OFDM 802.11a/g et 802.11n décodés dans l'app à tous les débits, HackRF seulement) ; manettes PlayStation, Nintendo et autres en Bluetooth, nommées quand elles s'allument, s'appairent ou répondent à une recherche (Bluetooth Classic sur 20 canaux à la fois avec un HackRF, 4 avec un PlutoSDR : mots de synchronisation, paquets FHS vérifiés par leur CRC). Un HackRF fait le tour des 27 canaux Xbox et du Bluetooth plus d'une fois par seconde, et revient entre-temps à une manette déjà trouvée. Les touches pressées s'affichent sur la ligne quand une manette les émet en clair, ce qui est rare : ces liaisons sont normalement chiffrées, et leurs touches ne peuvent pas être lues. La radio de la Xbox 360 n'a jamais été documentée : ses manettes ne sont pas reconnues |
| Attaques Wi-Fi | Ce que le Wi-Fi du téléphone ne peut pas montrer : les trames 802.11b (1 et 2 Mbit/s, DSSS) d'un canal 2,4 GHz sont décodées dans l'app (le canal du téléphone, 1, 6 et 11 à tour de rôle, ou les 13) et passées au crible : rafales de désauthentification (marquées forgées quand leurs numéros de séquence ne suivent pas les balises du point d'accès), jumeaux maléfiques (même nom, autre sécurité), points d'accès clonés (une adresse, deux horloges de balises), pièges Karma qui répondent à n'importe quel nom, inondations de balises et d'authentifications, et réseaux masqués dont une réponse de sonde a trahi le nom ; les réseaux alentour sont listés avec leur sécurité et leurs trames de gestion protégées. Il faut une radio qui monte à 2,4 GHz avec 5 MHz de bande (HackRF, PlutoSDR) |
| Wireless M-Bus | Compteurs d'eau, de chaleur, de gaz et d'électricité sur 868,95 MHz (T1, C1), même quand l'horloge du compteur est un peu décalée ; relevés quand ils ne sont pas chiffrés |
| Looking Glass | Le balayage matériel propre au HackRF (comme hackrf_sweep) : jusqu'à 6 GHz plusieurs fois par seconde, spectre, cascade, maintien du max et les porteuses les plus fortes, touchez-en une pour l'écouter (HackRF seulement) |
| TETRA | La radio numérique des secours dans de nombreux pays, des transports, des aéroports et de l'industrie (380–470 MHz ; en France les secours utilisent TETRAPOL) : codes pays et réseau de la cellule, code couleur, zone de localisation et chiffrement radio, taux d'erreur de sa signalisation sur 20 s, établissements d'appel, données courtes et intervalles de trafic comptés, et les appels en cours d'après son contrôle d'appel (groupe ou individuel, voix ou données, en clair, chiffré radio ou de bout en bout, intervalle de temps, porteuse et fréquence, durée, prise de parole montrée seulement comme « en émission ») ; la voix n'est jamais décodée (codec ETSI propriétaire, réseaux surtout chiffrés, correspondances privées), aucune identité, aucun contenu |
| TETRAPOL | La radio à 8 kbit/s de la police et de la gendarmerie (Acropol, Rubis) : trames trouvées dans les deux polarités, constante d'embrouillage et codage de bande déduits de leurs contrôles, puis la cellule (pays, système, station de base, zone de localisation), les appels de groupe annoncés par un canal de contrôle avec leur canal et s'ils sont en clair ou chiffrés, et tous les autres messages de signalisation par leur nom ; la voix est comptée, jamais décodée, rien n'est déchiffré |
| GSM-R | Le GSM du rail (921–925 MHz) : 0,6 s de toute la bande à la fois, les salves de correction de fréquence et de synchronisation de chaque porteuse trouvées, le canal de diffusion égalisé et décodé : opérateur, zone de localisation, identité de cellule, canaux voisins, interdite ou non ; rien de ce qui s'adresse à un train ou à un téléphone n'est lu |
| Fax météo | Les cartes météo des services météo et des marines en HF (DWD, Northwood, NOAA…) : signal de départ, phasage et arrêt, enregistrées en PNG |
| RTTY | Le téléscripteur en HF : bulletins météo du DWD (50 Bd, 450 Hz) et radioamateurs (45,45 Bd, 170 Hz), les tonalités trouvées n'importe où dans la bande passante |
| NOAA APT | Les images analogiques de NOAA 15, 18 et 19 sur 137 MHz, ligne par ligne grâce à leur synchro (les trois ont été éteints en 2025) |
| ProtoView | Les impulsions d'une télécommande, sonnette ou capteur inconnu (433, 868, 315 MHz…) : chronogramme, codage deviné (PWM, PPM, Manchester, NRZ), unité de base, bits et répétitions |
| Souris et claviers sans fil | Les appareils nRF24 (Logitech Unifying, Microsoft…) trouvés sur 2,4 GHz par leur CRC sans connaître leur adresse : type, canaux, et si les trames de souris Logitech sont exposées à MouseJack ; rien n'est émis, aucune frappe affichée (HackRF seulement) |
| NAVTEX | Les avis de sécurité maritime (518, 490, 4209,5 kHz) : avertissements de navigation et de coup de vent, prévisions, recherche et sauvetage, message par message de ZCZC à NNNN, caractères abîmés réparés par leur répétition ; enregistrables en texte |
| CW / PSK31 / MT63 | Les modes texte de la HF : morse (tonalité et vitesse trouvées seules), PSK31 (le signal le plus fort suivi, CAF) et MT63 (500, 1000 ou 2000 Hz de large, entrelacement court ou long trouvé seul) ; le JS8 est décodé dans l'outil FT8 / WSPR |
| Propagation HF | Des mesures réelles, sans radio : les ionosondes les plus proches (GIRO, via prop.kc2g.com) avec leur foF2, leur MUF sur 3000 km et la hauteur de la couche F2, chaque bande HF de 80 m à 6 m affichée ouverte, en sauts courts seulement (NVIS) ou fermée d'après la station récente la plus proche, l'indice Kp planétaire (calme, agité, orage avec son échelle G) et le flux solaire à 10,7 cm (NOAA SWPC) ; rien sur le téléphone n'est envoyé |

#### 📡 Émettre (HackRF seulement)

Le HackRF peut aussi émettre, seulement quand vous le demandez et seulement là où c'est permis :

- **Bandes radioamateurs** (les trois régions UIT réunies), avec votre **indicatif** et la case confirmant que vous êtes titulaire d'une **licence radioamateur**, tous deux dans les réglages d'émission de chaque outil :
  - **Écoute** : maintenez **Parler** pour envoyer le micro en NFM, AM, USB ou LSB (jamais en WFM) ; la réception se met en pause pendant que vous parlez.
  - **APRS** : votre propre **balise de position** (AX.25, AFSK 1200 bauds, FM) avec SSID, symbole et commentaire, une fois ou toutes les 10 à 30 minutes.
  - **SSTV** : une **photo** du téléphone, avec votre indicatif écrit dessus, en Robot 36, Martin M1, Scottie S1 ou PD120, sur 144,500 MHz en FM ou 14,230 / 7,171 / 3,735 MHz en BLU.

Chaque émission est vérifiée par rapport à ces bandes avant de commencer (et de nouveau dans le pilote de la radio), ne passe jamais par un convertisseur, et chaque émetteur a été vérifié dans les tests par les propres récepteurs de l'app. Le gain d'émission et l'amplificateur de 14 dB se règlent dans les réglages d'émission.

Chaque gain a un **mode automatique**, choisi par défaut, inspiré du guide de gain automatique d'[OnAir](https://on-air.dev) : il parcourt toute la plage de la radio (le LNA d'abord pour le meilleur facteur de bruit, puis le VGA par pas de 2 dB) pour garder le bruit du récepteur bien au-dessus de celui du convertisseur 8 bits, baisse aussitôt en cas d'écrêtage et remonte lentement, avec un profil par outil (signaux étroits, canaux larges, impulsions ADS-B, radio FM qui ménage le LNA). Il a été réglé dans les tests sur un étage d'entrée de HackRF simulé ; les valeurs utilisées s'affichent sous les puces de gain.

**Conseils** : tant qu'un outil tient la radio, une carte dit ce qui ne va pas : échantillons perdus sur le lien USB, radio qui manque d'alimentation (moins de la moitié des échantillons : hub alimenté ou câble en Y), téléphone qui ne suit pas, trames captées mais non décodées.

**PortaPack** : branché alors qu'il affiche Mayhem, le HackRF est mis dans son mode HackRF par l'app, sans bouton à presser (elle le demande à Mayhem par l'USB : il faut un Mayhem assez récent pour connaître la commande `hackrf`).

**Portée** : chaque récepteur a été mesuré sur des signaux en limite de réception, tels qu'ils arrivent à la radio (bruit pour une énergie par bit donnée, erreur de fréquence de la radio, horloge et filtre de l'émetteur). Le canal est centré sur le signal et resserré autour de lui, des détecteurs de tons remplacent le discriminateur FM quand le signal s'y prête (FLARM, Wireless M-Bus, ballons-sondes, pagers POCSAG), les impulsions ADS-B à cheval sur deux échantillons sont lues par un décodeur de Viterbi, et les trames dont le contrôle échoue sont réparées à partir de leurs bits les moins sûrs. Selon le récepteur, un signal 2 à 6 dB plus faible est décodé (jusqu'à deux fois la distance en terrain dégagé), et des tests de portée y tiennent chaque récepteur.

Les décodeurs fonctionnent avec la **radio seule** : ni le Wi-Fi ni le Bluetooth du téléphone ne sont utilisés. La page SDR se parcourt sans radio ; les outils ont besoin d'une radio prise en charge branchée en USB, sauf la propagation HF. Aucun pilote à installer : l'app parle elle-même à la radio grâce à l'USB hôte d'Android (un câble USB-C OTG suffit ; un hub alimenté aide si le téléphone coupe l'alimentation).

### 🚗 Wi-Fi + Bluetooth : wardriving

**Sélectionnez la carte Wi-Fi** (ou Bluetooth) : un **+** apparaît sur l'autre. Touchez-le : les deux cartes glissent l'une vers l'autre et forment une seule case, avec un dock pour la paire et le **Wardriving** comme outil phare. Le bouton de séparation sur la case les désassemble.

La paire a son propre **tableau de bord** :

- Un **score de coexistence** sur 100 : la façon dont le Bluetooth s'entend avec le Wi-Fi alentour, et ce qui le fait baisser (Wi-Fi du téléphone en 2,4 GHz, pire quand le son passe en Bluetooth, puisque les deux se relaient sur une même antenne ; réseaux puissants ; canaux d'annonce chargés ; nombreux appareils connectés à la fois), avec ce qu'il faut faire.
- Une **carte de la bande 2,4 GHz** : les réseaux Wi-Fi reçus, celui du téléphone en couleur, et les trois canaux où le Bluetooth LE s'annonce (37, 38, 39), chacun avec les canaux Wi-Fi qui le recouvrent et sa charge.
- Les **appareils vus sur les deux radios** : une TV, une imprimante, une enceinte ou une voiture a souvent une adresse Wi-Fi (Wi-Fi Direct, point d'accès) et une adresse Bluetooth voisines, tirées du même bloc du fabricant ; elles sont rapprochées en un seul appareil. Seules les adresses Bluetooth fixes le permettent : les téléphones et les montres changent la leur.

- Un cadran d'enregistrement avec la position GPS, des compteurs pour la session et la base, puis une liste compacte de chaque réseau Wi-Fi et appareil Bluetooth LE entendu, du plus fort au plus faible : une icône par protection Wi-Fi (ouvert, OWE, WEP, WPA, WPA2, WPA2/3, WPA3, EAP), l'icône de l'appareil pour les appareils Bluetooth identifiés sans doute possible, le type d'adresse Bluetooth (publique, statique, résolvable, anonyme) et le constructeur (registre OUI de l'IEEE).
- L'enregistrement tourne dans un **service de premier plan** : il continue écran éteint et application fermée, jusqu'à ce que vous l'arrêtiez.
- Tout reste dans une base de données sur le téléphone. **L'envoi vers WiGLE.net** est uniquement manuel, avec le nom d'API et le jeton de votre compte (jamais votre mot de passe). **Exporter** enregistre toute la base dans un fichier CSV au format WiGLE.
- Excluez une adresse MAC complète ou un préfixe constructeur (OUI), une par une ou en important une liste (et exportez-la) : elle reste dans la liste, grisée et marquée en rouge, mais n'est jamais enregistrée ni envoyée, et elle est effacée de la base. La liste est appliquée avant le premier scan d'une capture.
- **Caméras cachées** : réseaux Wi-Fi et appareils Bluetooth de fabricants de caméras ou portant un nom de caméra, un signal chaud / froid pour s'en approcher, et les ports vidéo (RTSP, ONVIF, Hikvision, Dahua, XMEye) des appareils du réseau Wi-Fi auquel vous êtes connecté. Des indices, pas des preuves : une caméra filaire n'émet rien.
- **Détecteur de drones** : le Remote ID (signalement électronique européen et américain) diffusé en Bluetooth LE (classique et longue portée) et en Wi-Fi (balises, Wi-Fi Aware) : position, hauteur et vitesse du drone, position et identifiant du télépilote, sur une carte, avec un moteur qui continue d'écouter application fermée.

### 📤 Exports

Uniquement quand vous le demandez, à l'emplacement que vous choisissez :
- **CSV** : test de débit, cartes de couverture, drive test, test de censure, avions, ballons-sondes, navires, APRS, ACARS, VDL Mode 2, POCSAG, TPMS, capteurs ISM, compteurs, appels ASN, LoRaWAN / Sigfox, paquets Meshtastic et MeshCore, LoRa APRS, balises 406 MHz, Z-Wave, Zigbee, ANT+, journal de handover, wardriving (format WiGLE) ;
- **KML** : drive test ;
- **PNG** : images Meteor-M et SSTV ;
- **Journal de debug** (Réglages, Application) : un journal détaillé de l'app, 50 Mo au plus, à partager ou enregistrer pour signaler un bug, ou à vider.

L'application ne garde aucune copie : rien n'est enregistré sans votre action.

Le journal de debug reste sur le téléphone tant que vous ne le partagez ou ne l'enregistrez pas.

---

## 🔐 Autorisations

| Autorisation | Pourquoi |
| --- | --- |
| Position précise | Scans Wi-Fi, cellules, GNSS (imposée par Android) |
| Appareils à proximité | Scan et connexion Bluetooth |
| Téléphone | Opérateur, cellules, double SIM |
| Caméra | Carte de couverture en réalité augmentée (demandée seulement à son lancement) |
| NFC | Lecture et écriture des badges et des cartes (sans demande : Android demande seulement d'activer le NFC) |
| Notifications | Alertes des veilles en arrière-plan (lunettes connectées, fausses antennes et SIM swap, drones) |
| Réseau local (Android 17) | Scan du LAN, ping, scan de ports |
| Contrôle du réseau | Activer les données mobiles pour les tests de l'opérateur pendant que le Wi-Fi reste connecté (sans demande) |
| Installer des applications | Mise à jour intégrée |

Aucun compte, aucune publicité, aucun traceur. Internet sert aux mises à jour, au test de débit (serveurs Speedtest.net d'Ookla : votre adresse IP est partagée avec Ookla et l'opérateur du serveur), au test de censure, aux recherches de vulnérabilités de l'audit des appareils (NVD, noms et versions des logiciels uniquement), au test de fuites VPN (Cloudflare, Akamai et serveurs whois), aux tests de l'opérateur de l'audit du réseau mobile (httpbin.org et Cloudflare, par les données mobiles : si votre opérateur ajoute votre numéro aux requêtes web, httpbin.org le voit, comme tout site ouvert en HTTP simple), aux recherches de failles de firmware de l'audit Bluetooth (NVD, fabricant et modèle uniquement), aux éléments de satellites (CelesTrak) et aux données d'antennes. La réalité augmentée utilise « Services Google Play pour la RA » s'il est installé ; sinon le podomètre prend le relais.

---

## ⚖️ Usage responsable

- Le SDR n'émet **que par les trois fonctions d'émission ci-dessus**, sur les bandes radioamateurs avec votre indicatif et votre licence. Vous répondez de ce que vous émettez : respectez le plan de bandes, les limites de puissance et de temps d'émission de votre pays, et utilisez une antenne ou un filtre adaptés, car le HackRF émet aussi des harmoniques. Brouillage, leurrage (GPS, ADS-B, AIS), balises de détresse, radiodiffusion et rejeu des télécommandes des autres ne sont pas proposés et ne le seront jamais.
- Respectez la législation de votre pays sur l'écoute des fréquences.
- Les outils de sécurité Wi-Fi (audit du réseau, audit des appareils, scan de ports) sont faits pour **vos propres réseaux** ou ceux que vous avez l'autorisation de tester : l'audit des appareils tente des connexions anonymes, comme le ferait un intrus. De même pour l'audit des appareils Bluetooth, qui se connecte aux appareils que vous choisissez.
- Les messages de pagers (POCSAG) et les conversations de talkies-walkies (PMR446) sont des **correspondances privées** : dans de nombreux pays, dont la France, il est interdit de divulguer ou d'utiliser ce que vous entendez.
- Le lecteur de carte bancaire NFC n'affiche que ce que lit n'importe quel terminal sans le code, jamais le numéro complet, et ne garde rien. Lire, écrire ou copier une carte qui n'est pas la vôtre, ou un badge que vous n'avez pas le droit de copier, n'est pas son but.
- Verrouiller un badge est **définitif** : plus aucun téléphone ne pourra y écrire.
- Le wardriving enregistre où se trouvent les réseaux ; une fois envoyés à WiGLE.net, ils sont publics. Excluez les adresses que vous ne voulez pas y voir.
- Le détecteur de lunettes connectées dit que des lunettes équipées d'une caméra sont à portée, pas qu'elles filment ni qui les porte : n'importunez jamais personne à cause d'une alerte.
- « Traqueurs à proximité » et « Brouillage et leurrage » servent à **vous protéger**, pas à pister ou gêner les autres.

---

## 🛠️ Compiler

```bash
./gradlew :app:assembleDebug        # APK de debug
./gradlew :app:testDebugUnitTest    # tests (Robolectric) et captures d'écran
./gradlew :app:lintDebug            # lint
```

Il faut un JDK récent et le SDK Android (API 37). Les scripts `scripts/` servent à récupérer les polices et à générer la carte du monde.

### 🌍 Traductions

L'anglais est la langue par défaut (`app/src/main/res/values/strings.xml`) ; chaque traduction a son propre dossier, comme `values-fr/`. Tous les textes affichés par l'app passent par ces fichiers, pluriels compris.

### 🚀 Publier une version

1. Mettre à jour `versionCode` et `versionName` dans `app/build.gradle.kts`.
2. Écrire le tag dans `.github/release-version` (par ex. `v1.3`) et les notes dans `.github/release-notes/v1.3.md`.
   Les notes sont en anglais (c'est ce qu'affiche GitHub), suivies de chaque traduction dans un commentaire HTML : `<!-- fr`, les notes en français, puis `-->`. L'application montre celle qui correspond à la langue du téléphone, sinon l'anglais.
3. Lancer le workflow GitHub Actions « Release » : à la main (Actions → Release → Run workflow), en poussant un tag `v*`, ou par un push qui **modifie `.github/release-version`** (sur **n'importe quelle** branche, pas seulement `main` : ne touchez ce fichier que pour publier). Il construit l'APK signé et crée la release avec `AllRadioTools-v1.3.apk` et une copie compressée (`.apk.gz`) que la mise à jour intégrée préfère, environ 60 % plus légère à télécharger. Un tag qui existe déjà reste sur son commit : supprimez-le avant de publier à nouveau.

Le workflow a besoin des secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` et `KEY_PASSWORD`. Modifier un fichier de notes plus tard met à jour automatiquement la release publiée.

---

## 📜 Licence

All Radio Tools est un logiciel libre publié sous la [licence publique générale GNU v3.0](LICENSE) : vous pouvez l'utiliser, l'étudier, le partager et le modifier, à condition que les versions dérivées restent sous la même licence et publient leur code source. Les décodeurs portés d'OnAir sont aussi soumis à ses [conditions supplémentaires](ADDITIONAL-TERMS.md) au titre de l'article 7 de la GPL : conserver leurs mentions de copyright, ainsi que l'attribution « Based on OnAir by Kristijonas Adomaitis - https://on-air.dev » et un lien vers ses contributeurs dans les mentions légales du programme (l'écran À propos de l'app).

---

## 🙏 Remerciements

- [OONI](https://ooni.org) pour la méthode du test de censure et ses listes de tests par pays.
- La [NVD](https://nvd.nist.gov) (NIST) et le catalogue [Known Exploited Vulnerabilities](https://www.cisa.gov/known-exploited-vulnerabilities-catalog) de la CISA pour l'audit des appareils.
- [AirGuard](https://github.com/seemoo-lab/AirGuard) (SEEMOO, TU Darmstadt) pour la détection des traqueurs et les règles qui distinguent une balise près de son propriétaire d'une balise qui vous suit.
- [rs1729/RS](https://github.com/rs1729/RS) pour les formats de sondes.
- [rtl_433](https://github.com/merbanan/rtl_433) pour les formats des capteurs de pression des pneus et des capteurs ISM.
- [PortaPack Mayhem](https://github.com/portapack-mayhem/mayhem-firmware) (GPL-3.0), dont les récepteurs TETRA (codage canal), fax météo, RTTY (Baudot), NOAA APT, ProtoView et nRF24 ont été portés, et [HackRF](https://github.com/greatscottgadgets/hackrf) (GPL-2.0) pour le protocole du mode balayage de hackrf_sweep.
- [OnAir](https://on-air.dev) (GPL-3.0-or-later, Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors), dont les décodeurs ont été portés pour les capteurs ISM, FLARM, Wireless M-Bus, ASN, VDL Mode 2, DECT, DMR / dPMR, Sigfox, Horus, Mode A/C, la télémesure CubeSat, les balises 406 MHz, Z-Wave, le SSTV, Zigbee / 802.15.4, ANT+, la stéréo FM et le RDS, le compteur d'activité des bandes montantes GSM / 4G les registres Comm-B de l'ADS-B, les décodeurs NAVTEX et HFDL, NXDN, YSF, P25, D-STAR et M17, SSDV (d'après [fsphil/ssdv](https://github.com/fsphil/ssdv), GPL-3.0), les décodeurs CW, PSK31, MT63 et JS8 (d'après fldigi et JS8Call) et le suppresseur de parasites, et dont les corrections de l'accrochage Meteor-M ont été adaptées (son enregistrement d'une vraie PLB a servi à vérifier le décodeur 406 MHz).
- [SoftRF](https://github.com/lyusupov/SoftRF) (GPL-3.0), dont le code FLARM (CRC des trames, clés et format du protocole de 2024) a été porté.
- [xone](https://github.com/medusalix/xone) (GPL-2.0) pour les faits sur les trames des manettes Xbox ; rien de son code n'est utilisé.
- Les [captures d'une manette Xbox One](https://gist.github.com/berkus/bacdd6bdad10ab83c8179a9802998ed3) et de son adaptateur par Alfred Krohmer, et les enregistrements de trames 802.11 d'[openofdm](https://github.com/jhshi/openofdm), sur lesquels le récepteur a été vérifié.
- [gr-lora_sdr](https://github.com/tapparelj/gr-lora_sdr) (EPFL) pour le récepteur LoRa.
- [Meshtastic](https://github.com/meshtastic/firmware) (firmware et protobufs, GPL-3.0) et [MeshCore](https://github.com/meshcore-dev/MeshCore) (MIT) pour leurs formats de paquets ; les vrais paquets MeshCore de [meshcore-decoder](https://github.com/michaelhart/meshcore-decoder) et le vecteur de référence de [meshtastic-sniffer](https://github.com/alphafox02/meshtastic-sniffer), contre lesquels les décodeurs ont été vérifiés.
- [dji_droneid](https://github.com/proto17/dji_droneid) (MIT, © 2022 David Protzman) pour la rafale DroneID et sa démodulation, et l'article et les enregistrements [DroneSecurity](https://github.com/RUB-SysSec/DroneSecurity) de la Ruhr-Universität Bochum pour son contenu, sur lesquels sa lecture a été vérifiée.
- Les enregistrements et sources de [rtl_433_tests](https://github.com/merbanan/rtl_433_tests), [dumpvdl2](https://github.com/szpajder/dumpvdl2), [multimon-ng](https://github.com/EliasOenal/multimon-ng), [horusdemodlib](https://github.com/projecthorus/horusdemodlib), [DSD-FME](https://github.com/lwvmobile/dsd-fme) et [SatDump](https://github.com/SatDump/SatDump), contre lesquels les décodeurs ont été vérifiés, ainsi que l'enregistrement VDL-M2 de sigidwiki.
- [mbelib](https://github.com/szechyjs/mbelib) (ISC) pour les décodeurs vocaux AMBE+2 et IMBE, et [dsd](https://github.com/szechyjs/dsd) (ISC) pour la disposition des trames vocales P25. L'AMBE+2 et l'IMBE sont couverts par des brevets dans certains pays : ce code est fourni à des fins de recherche et d'enseignement.
- [librtlsdr](https://github.com/osmocom/rtl-sdr) (osmocom, GPL-2.0-or-later) et [libairspy](https://github.com/airspy/airspyone_host) (BSD-3-Clause) pour les pilotes RTL-SDR et Airspy, et [libiio](https://github.com/analogdevicesinc/libiio) (LGPL-2.1-or-later) pour celui du PlutoSDR.
- [WiGLE](https://wigle.net) pour le format de fichier du wardriving et l'API d'envoi.
- Google [GNSS Measurement Tools](https://github.com/google/gps-measurement-tools) pour la lecture de l'heure depuis l'horloge GNSS brute.
- Le Centre de services GNSS européen pour les clés publiques et l'arbre de Merkle d'OSNMA, les [OSNMA Receiver Guidelines](https://www.euspa.europa.eu/sites/default/files/2024-03/Galileo_OSNMA_Receiver_Guidelines_v1.3.pdf), et [OSNMAlib](https://github.com/Algafix/OSNMA) (EUPL-1.2) avec les vecteurs de test officiels d'OSNMA, contre lesquels l'authentification Galileo a été vérifiée.
- Roboto Flex, Google Sans Flex et Material Symbols pour l'interface.

---

## ⭐ Historique des étoiles

<a href="https://www.star-history.com/?repos=toftmalone%2Fall-radio-tools&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=toftmalone/all-radio-tools&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=toftmalone/all-radio-tools&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=toftmalone/all-radio-tools&type=date&legend=top-left" />
 </picture>
</a>
