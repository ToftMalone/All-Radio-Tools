package com.allnetworktools.data

import com.allnetworktools.R
import com.allnetworktools.util.S

/** A first name read in a device's name, and how sure the guess is. */
data class OwnerName(val name: String, val sure: Boolean)

/**
 * What Bluetooth gives away about people: names that carry a first name ("AirPods de Thomas"), fixed addresses that
 * let a device be followed from day to day, serial numbers in names, what an iPhone says about its user (screen,
 * call, driving), and the hashes of phone numbers and e-mail addresses that AirDrop and Wi-Fi password sharing send.
 * Everything is read from advertisements, without connecting.
 */
object BleLeaks {
    /** Words that name products, not people. */
    private val Products = setOf(
        "airpods", "iphone", "ipad", "ipod", "macbook", "imac", "mac", "homepod", "apple", "watch", "galaxy", "buds", "pixel", "beats",
        "powerbeats", "jbl", "bose", "sony", "xiaomi", "redmi", "poco", "oneplus", "huawei", "honor", "oppo", "realme", "vivo", "nothing",
        "phone", "tablet", "kindle", "fitbit", "garmin", "surface", "laptop", "pc", "tv", "speaker", "headphones", "earbuds", "airpod",
        "motorola", "moto", "nokia", "samsung", "google", "nest", "echo", "alexa", "sonos", "marshall", "sennheiser", "jabra", "anker",
        "soundcore", "ultimate", "ears", "boom", "flip", "charge", "pulse", "go", "clip", "xperia", "band", "mi", "amazfit", "polar",
        "suunto", "whoop", "oura", "ring", "tile", "airtag", "smarttag", "keyboard", "mouse", "trackpad", "pencil", "controller",
        "xbox", "playstation", "dualsense", "switch", "joy-con", "car", "carplay", "android", "auto", "tab", "book", "matebook", "thinkpad",
        "dell", "hp", "lenovo", "asus", "acer", "msi", "razer", "logitech", "mx", "pebble", "fossil", "withings", "scale", "toothbrush",
        // Car makes and models, for car kits ("Clio de Marc"); not those that are also first names (Mercedes, Zoe, Mégane).
        "peugeot", "renault", "citroen", "citroën", "ds", "dacia", "tesla", "bmw", "audi", "benz", "toyota", "ford", "opel", "fiat", "kia",
        "hyundai", "nissan", "volvo", "skoda", "škoda", "mazda", "honda", "volkswagen", "vw", "seat", "cupra", "jeep", "lexus", "suzuki",
        "mitsubishi", "porsche", "clio", "golf", "polo", "yaris", "corsa", "sandero", "twingo", "captur", "kangoo", "qashqai", "tiguan",
        "uconnect", "parrot",
    )

    /** Words around a device name that are not first names. */
    private val NotNames = setOf(
        "pro", "max", "mini", "plus", "ultra", "air", "lite", "se", "home", "the", "my", "mon", "ma", "mes", "le", "la", "les", "du", "des",
        "new", "neuf", "old", "work", "travail", "perso", "personal", "family", "famille", "papa", "maman", "mum", "mom", "dad", "mama",
        "kids", "enfants", "salon", "cuisine", "chambre", "bureau", "office", "kitchen", "living", "room", "bedroom", "garage", "jardin",
        "garden", "voiture", "auto", "studio", "sport", "fit", "edge", "fold", "flip", "note", "case", "left", "right", "gauche", "droite",
        "series", "gen", "generation", "edition", "classic", "active", "wireless", "bluetooth", "ble", "le", "audio", "music", "musique",
        "unknown", "inconnu", "device", "appareil", "test", "demo", "default", "new", "black", "white", "noir", "blanc", "blue", "bleu",
        "red", "rouge", "green", "vert", "pink", "rose", "gold", "silver", "gris", "grey", "gray", "space", "midnight", "starlight",
        "of", "von", "van", "de", "di", "da", "do", "del", "della", "av", "af",
    )

    /** Common first names in the app's languages: needed when nothing but the shape of the name says it is one. */
    private val FirstNames: Set<String> = setOf(
        "adam", "agathe", "agnieszka", "ahmed", "ahmet", "aicha", "aiko", "alain", "alberto", "alejandro", "alessandro", "alessia", "alex", "alexandre",
        "alexei", "alfie", "ali", "alice", "amanda", "amelia", "amina", "amine", "amit", "amy", "ana", "anastasia", "andre", "andrea",
        "andreas", "andrei", "andres", "andrew", "andy", "anja", "anjali", "anna", "anne", "annie", "anthony", "antoine", "antonio", "archie",
        "arjun", "arthur", "ashley", "aurelie", "ava", "ayse", "barbara", "beatriz", "ben", "benjamin", "betty", "bilal", "birgit", "bob",
        "brandon", "brian", "brigitte", "bruno", "camille", "can", "carlos", "carmen", "carol", "caroline", "catarina", "catherine", "celine", "chantal",
        "charles", "charlie", "charlotte", "chiara", "chloe", "chris", "christine", "christopher", "claire", "clara", "claudia", "clement", "cristina", "damien",
        "daniel", "dave", "david", "davide", "deepak", "diego", "diogo", "dmitri", "dominique", "donna", "eduardo", "ekaterina", "elena", "elif",
        "elisa", "elise", "elizabeth", "ella", "elodie", "emilie", "emily", "emma", "emre", "enzo", "eric", "ethan", "eva", "ewa",
        "fatima", "fatma", "federica", "federico", "felix", "fernando", "finn", "florian", "francesca", "francesco", "francisco", "francois", "francoise", "freddie",
        "gabriel", "george", "giorgia", "giorgio", "giulia", "giuseppe", "goncalo", "grace", "guillaume", "hamza", "hannah", "hans", "hao", "harry",
        "haruto", "helen", "helene", "henry", "hiroshi", "holly", "hugo", "hyun", "ibrahim", "imane", "ines", "irina", "isabel", "isabella",
        "isabelle", "ivan", "jack", "jacob", "jacques", "jade", "jakub", "james", "jan", "jana", "jasmine", "jason", "javier", "jean",
        "jennifer", "jessica", "ji", "jim", "joana", "joanna", "joao", "joe", "john", "jonas", "jorge", "jose", "joseph", "joshua",
        "juan", "jules", "julian", "julie", "julien", "juliette", "jun", "jurgen", "justin", "kamil", "karen", "karim", "katarzyna", "kate",
        "katharina", "katie", "kenji", "kevin", "kim", "klaus", "kyle", "laura", "laurent", "lea", "leila", "lena", "leo", "leon",
        "leonie", "li", "lily", "lina", "linda", "lisa", "lola", "lorenzo", "louis", "louise", "luca", "lucas", "lucia", "lucie",
        "lucy", "luis", "lukas", "luke", "mael", "magda", "manon", "manuel", "marco", "marek", "margaux", "maria", "mariana", "marie",
        "mario", "marion", "mark", "markus", "marta", "martin", "martina", "martine", "mary", "mathis", "matilde", "matteo", "matthew", "max",
        "maxime", "maximilian", "megan", "mehdi", "mehmet", "melanie", "meriem", "mia", "michael", "michel", "michelle", "miguel", "mike", "mikhail",
        "mila", "min", "ming", "mohamed", "monika", "monique", "moritz", "mustafa", "nabil", "nadia", "nancy", "natasha", "nathalie", "nathan",
        "nick", "nicolas", "nicole", "niklas", "nina", "noah", "nuno", "olga", "oliver", "olivia", "olivier", "omar", "oscar", "pablo",
        "paolo", "patricia", "patrick", "paul", "paula", "pauline", "pawel", "pedro", "peter", "petra", "philippe", "pierre", "pilar", "piotr",
        "priya", "quentin", "rachel", "rachid", "rafael", "rahul", "raj", "raphael", "raquel", "raul", "rayan", "rebecca", "ricardo", "richard",
        "rita", "robert", "roberto", "romain", "rosa", "rose", "rui", "ruth", "ryan", "sabine", "sakura", "salma", "sam", "samir",
        "sandra", "sandrine", "sara", "sarah", "sebastien", "seo", "sergei", "sergio", "sharon", "silvia", "simon", "simone", "sofia", "sofiane",
        "sophia", "sophie", "stefan", "stefano", "steve", "steven", "susan", "susanne", "svetlana", "sylvie", "tatiana", "teresa", "theo", "thomas",
        "tiago", "tim", "tobias", "tom", "tomasz", "tony", "tyler", "ursula", "uwe", "valentina", "valerie", "victoire", "vincent", "wei",
        "william", "wolfgang", "yasmine", "yassine", "youssef", "yuki", "yusuf", "zeynep", "zoe",
    )

    private fun plain(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).filter { it.isLetter() || it == '-' }

    private val Possessive = Regex("""^(.+?)['’]s\s+(.+)$""")
    private val ApostropheOnly = Regex("""^(.+?s)['’]\s+(.+)$""")
    private val Of = Regex("""^(.+?)\s+(?:(?:de|di|da|do|dos|das|del|della|von|van|av|af)\s+|d['’])(.+)$""", RegexOption.IGNORE_CASE)
    private val Bracket = Regex("""[(\[]([^)\]]+)[)\]]""")
    private val Separator = Regex("""^(.+?)\s*[-–|:]\s*(.+)$""")

    private fun isProduct(word: String) =
        word.lowercase().trim('.', ',').split('-', '_').any { it in Products } || Regex("""\d""").containsMatchIn(word)

    /** Model suffixes that are also first names ("Max"): only a name after "de", "'s"…, never alone next to a product. */
    private val Suffixes = setOf("pro", "max", "mini", "plus", "ultra", "air", "lite", "se")

    /** [known]: the word must be a common first name, for guesses from the shape of the name alone. */
    private fun asName(text: String, needCapital: Boolean, known: Boolean = false): String? {
        val w = text.trim().split(Regex("""\s+""")).firstOrNull()?.trim('.', ',', '!', '"', '«', '»') ?: return null
        if (w.length !in 2..20 || !w.all { it.isLetter() || it == '-' || it == '\'' || it == '’' }) return null
        val l = w.lowercase()
        if ((l in NotNames && !(l in Suffixes && !needCapital)) || l.split('-').any { it in Products }) return null
        val listed = plain(w).split('-').first() in FirstNames
        if (known && !listed) return null
        if (needCapital && !w[0].isUpperCase()) return null
        // Lower case after "de" or "'s" ("AirPods de rechange") is a word, unless it is a known first name.
        if (!w[0].isUpperCase() && !listed) return null
        // Shouting product names (BOSE, JBL) are not names; a first name has lower case letters after the first.
        if (w.all { !it.isLetter() || it.isUpperCase() }) return null
        return w.replaceFirstChar { it.uppercase() }
    }

    /** The first name a device's name carries, if any. */
    fun ownerName(deviceName: String?): OwnerName? {
        val n = deviceName?.trim()?.takeIf { it.length >= 4 } ?: return null
        Possessive.matchEntire(n)?.let { m -> asName(m.groupValues[1].split(Regex("""\s+""")).last(), false)?.let { return OwnerName(it, true) } }
        ApostropheOnly.matchEntire(n)?.let { m -> asName(m.groupValues[1].split(Regex("""\s+""")).last(), true)?.let { return OwnerName(it, true) } }
        Of.matchEntire(n)?.let { m -> if (m.groupValues[1].split(Regex("""\s+""")).any(::isProduct)) asName(m.groupValues[2], false)?.let { return OwnerName(it, true) } }
        Bracket.find(n)?.let { m -> if (n.replace(m.value, " ").split(Regex("""\s+""")).any(::isProduct)) asName(m.groupValues[1], true, known = true)?.let { return OwnerName(it, false) } }
        Separator.matchEntire(n)?.let { m ->
            val (a, b) = m.groupValues[1] to m.groupValues[2]
            if (a.split(Regex("""\s+""")).any(::isProduct)) asName(b, true, known = true)?.let { return OwnerName(it, false) }
            if (b.split(Regex("""\s+""")).any(::isProduct)) asName(a, true, known = true)?.let { return OwnerName(it, false) }
        }
        // "iPhone Thomas", "Thomas iPhone": a product and one other word that looks like a first name.
        val words = n.split(Regex("""\s+"""))
        if (words.size in 2..3 && words.any(::isProduct)) {
            words.filterNot(::isProduct).singleOrNull()?.let { w -> asName(w, true, known = true)?.let { return OwnerName(it, false) } }
        }
        return null
    }

    private val HexId = Regex("""(?:^|[\s_\-(\[#])([0-9A-Fa-f]{4,12})(?:[)\]]|$)""")

    /** A serial or address piece in a name ("JBL Flip 5 3A7F"): it identifies the device even when its address changes. */
    fun nameIdentifier(deviceName: String?): String? {
        val n = deviceName ?: return null
        return HexId.findAll(n).map { it.groupValues[1] }.lastOrNull { id ->
            val letters = id.count { it.isLetter() }
            id.any { it.isDigit() } && (letters > 0 || id.length >= 6) && !id.matches(Regex("""(19|20)\d\d"""))
        }
    }

    /** Apple Continuity messages, type → payload. */
    private fun continuity(ads: List<AdStructure>): List<Pair<Int, ByteArray>> {
        val d = Ad.manufacturer(ads)[0x004C] ?: return emptyList()
        val out = mutableListOf<Pair<Int, ByteArray>>()
        var i = 0
        while (i + 2 <= d.size) {
            val t = d.u8(i); val l = d.u8(i + 1)
            if (t == 0) break
            out += t to d.copyOfRange(i + 2, minOf(i + 2 + l, d.size))
            i += 2 + l
        }
        return out
    }

    /** What an iPhone's Nearby Info says its user is doing (Martin et al., "Handoff All Your Privacy", 2019). */
    fun appleActivity(ads: List<AdStructure>): Int? {
        val p = continuity(ads).firstOrNull { it.first == 0x10 }?.second ?: return null
        if (p.isEmpty()) return null
        return when (p.u8(0) and 0x0F) {
            3 -> R.string.leak_act_idle
            5 -> R.string.leak_act_music
            7 -> R.string.leak_act_screen
            9 -> R.string.leak_act_video
            10 -> R.string.leak_act_watch
            11 -> R.string.leak_act_recent
            13 -> R.string.leak_act_driving
            14 -> R.string.leak_act_call
            else -> null
        }
    }

    private val RenameFix get() = S(R.string.leak_rename_fix)

    /** The leaks of one device heard nearby. [ouiVendor]: the maker of its address prefix, when the address is public. */
    fun device(d: BleDevice, ouiVendor: String?): List<SecCheck> = buildList {
        val name = d.name
        ownerName(name)?.let { o ->
            add(
                if (o.sure) SecCheck(CheckLevel.Bad, S(R.string.leak_name_title, o.name), S(R.string.leak_name_detail, name!!), RenameFix)
                else SecCheck(CheckLevel.Warn, S(R.string.leak_name_maybe_title, o.name), S(R.string.leak_name_detail, name!!), RenameFix),
            )
        }
        when (d.addressKind(ouiVendor != null)) {
            BleAddrKind.Public -> add(SecCheck(CheckLevel.Warn, S(R.string.leak_addr_title), fixedAddress(d.address, ouiVendor), S(R.string.leak_addr_fix)))
            BleAddrKind.Static -> add(SecCheck(CheckLevel.Warn, S(R.string.leak_addr_title), S(R.string.leak_addr_static_detail, d.address), S(R.string.leak_addr_fix)))
            BleAddrKind.Resolvable -> if (nameIdentifier(name) == null && ownerName(name) == null) add(SecCheck(CheckLevel.Good, S(R.string.leak_addr_private_title), S(R.string.leak_addr_private_detail)))
            else -> Unit
        }
        nameIdentifier(name)?.let { id -> add(SecCheck(CheckLevel.Warn, S(R.string.leak_id_title, id), S(R.string.leak_id_detail, name!!), RenameFix)) }
        val apple = continuity(d.ads)
        apple.firstOrNull { it.first == 0x0F && it.second.size >= 2 && it.second.u8(1) == 0x08 }?.let {
            add(SecCheck(CheckLevel.Bad, S(R.string.leak_wifi_share_title), S(R.string.leak_wifi_share_detail), S(R.string.leak_wifi_share_fix)))
        }
        if (apple.any { it.first == 0x05 }) add(SecCheck(CheckLevel.Warn, S(R.string.leak_airdrop_title), S(R.string.leak_airdrop_detail), S(R.string.leak_airdrop_fix)))
        appleActivity(d.ads)?.let { a -> add(SecCheck(CheckLevel.Info, S(R.string.leak_activity_title, S(a)), S(R.string.leak_activity_detail), S(R.string.leak_activity_fix))) }
        if (apple.any { it.first == 0x0E }) add(SecCheck(CheckLevel.Info, S(R.string.leak_hotspot_title), S(R.string.leak_hotspot_detail)))
        if (apple.any { it.first == 0x07 }) add(SecCheck(CheckLevel.Info, S(R.string.leak_airpods_title), S(R.string.leak_airpods_detail)))
        Ad.manufacturer(d.ads)[0x0006]?.takeIf { it.size >= 2 && it.u8(0) == 0x01 && (it.u8(1) and 0x3F) in setOf(9, 15, 16) }?.let {
            add(SecCheck(CheckLevel.Info, S(R.string.leak_windows_title), S(R.string.leak_windows_detail), S(R.string.leak_windows_fix)))
        }
        if (runCatching { BleSensors.parse(d.ads, name) != null }.getOrDefault(false)) {
            add(SecCheck(CheckLevel.Info, S(R.string.leak_readings_title), S(R.string.leak_readings_detail)))
        }
    }.sortedBy { it.level.ordinal }

    /**
     * The leaks of a Bluetooth classic device a search found: it answers anyone's search, and its address, public and
     * fixed, follows it everywhere.
     */
    fun classic(d: ClassicDevice, ouiVendor: String?): List<SecCheck> = buildList {
        val name = d.name
        val hide = S(R.string.leak_classic_visible_fix)
        ownerName(name)?.let { o ->
            add(
                if (o.sure) SecCheck(CheckLevel.Bad, S(R.string.leak_name_title, o.name), S(R.string.leak_name_detail, name!!), RenameFix)
                else SecCheck(CheckLevel.Warn, S(R.string.leak_name_maybe_title, o.name), S(R.string.leak_name_detail, name!!), RenameFix),
            )
        }
        add(SecCheck(CheckLevel.Warn, S(R.string.leak_classic_visible_title), S(R.string.leak_classic_visible_detail), hide))
        // Making it invisible is the only way not to give its address: told once, on the check above.
        add(SecCheck(CheckLevel.Warn, S(R.string.leak_addr_title), fixedAddress(d.address, ouiVendor)))
        nameIdentifier(name)?.let { id -> add(SecCheck(CheckLevel.Warn, S(R.string.leak_id_title, id), S(R.string.leak_id_detail, name!!), RenameFix)) }
    }.sortedBy { it.level.ordinal }

    /** A public address, with its maker when known. */
    private fun fixedAddress(address: String, vendor: String?) =
        if (vendor != null) S(R.string.leak_addr_public_detail, address, vendor) else S(R.string.leak_addr_fixed_detail, address)

    /** What this phone and its paired devices give away. */
    fun phone(adapterName: String?, discoverable: Boolean, bonded: List<BondedDevice>): List<SecCheck> = buildList {
        val own = ownerName(adapterName)
        if (own != null) {
            add(SecCheck(if (own.sure) CheckLevel.Bad else CheckLevel.Warn, S(R.string.leak_phone_name_title, own.name), S(R.string.leak_phone_name_detail, adapterName!!), S(R.string.leak_phone_name_fix)))
        } else if (adapterName != null) {
            add(SecCheck(CheckLevel.Good, S(R.string.leak_phone_name_ok_title), S(R.string.leak_phone_name_ok_detail, adapterName)))
        }
        if (discoverable) add(SecCheck(CheckLevel.Warn, S(R.string.leak_visible_title), S(R.string.leak_visible_detail), S(R.string.leak_visible_fix)))
        bonded.forEach { b ->
            ownerName(b.name)?.let { o -> add(SecCheck(if (o.sure) CheckLevel.Bad else CheckLevel.Warn, S(R.string.leak_paired_title, b.name), S(R.string.leak_paired_detail, o.name), RenameFix)) }
            nameIdentifier(b.name)?.let { id -> add(SecCheck(CheckLevel.Info, S(R.string.leak_paired_id_title, b.name), S(R.string.leak_paired_id_detail, id))) }
        }
    }.sortedBy { it.level.ordinal }
}
