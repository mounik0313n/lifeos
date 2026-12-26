package com.vaultflow.shared.ui.i18n

/**
 * UI language for the app chrome (product review 2026-12-26, build #3). Driven by the onboarding profile
 * (`profile.set` field `language`), switchable in Settings. Only chrome is translated: task titles, notes and other
 * user data are always shown exactly as typed.
 */
enum class UiLang(val code: String, val nativeName: String) {
    EN("en", "English"),
    TE("te", "తెలుగు"),
    HI("hi", "हिन्दी"),
    ;

    companion object {
        /** `en` / `te` / `hi` (any case); anything else is English. */
        fun fromCode(code: String?): UiLang = entries.firstOrNull { it.code == code?.trim()?.lowercase() } ?: EN
    }
}

/**
 * One string id per UI label, with its English, Telugu (Telugu script) and Hindi (Devanagari) text.
 * A null translation falls back to English. Telugu / Hindi are MACHINE-DRAFTED and need a native speaker's review
 * (docs/plans/ui-language.md). Copy follows the tone guide (product review §5): calm, short, no "!", tech nouns
 * in English where people say them that way, Latin digits. `{0}`, `{1}` are positional arguments.
 */
enum class S(val en: String, val te: String?, val hi: String?) {
    // Navigation (sidebar, bottom bar, hubs, titles)
    NAV_NOW("Now", "ఇప్పుడు", "अभी"),
    NAV_PLAN("Plan", "ప్లాన్", "प्लान"),
    NAV_INBOX("Inbox", "ఇన్‌బాక్స్", "इनबॉक्स"),
    NAV_ASK("Ask", "అడగండి", "पूछें"),
    NAV_LIFE("Life", "జీవితం", "ज़िंदगी"),
    NAV_VAULT("Vault", "వాల్ట్", "वॉल्ट"),
    NAV_MORE("More", "మరిన్ని", "और"),
    NAV_SETTINGS("Settings", "సెట్టింగ్‌లు", "सेटिंग्स"),
    NAV_GOALS("Goals", "లక్ష్యాలు", "लक्ष्य"),
    NAV_NIGHT("Night", "రాత్రి", "रात"),
    NAV_SYSTEM("System", "సిస్టమ్", "सिस्टम"),
    NAV_TODAY("Today", "ఈరోజు", "आज"),
    TITLE_GOALS("Goals & habits", "లక్ష్యాలు, అలవాట్లు", "लक्ष्य और आदतें"),
    SUB_NOW_OPEN("{0} open", "{0} మిగిలాయి", "{0} बाकी"),
    SUB_PLAN_BLOCKS("{0} blocks", "{0} బ్లాక్‌లు", "{0} ब्लॉक"),
    SUB_PLAN_NONE("no plan yet", "ఇంకా ప్లాన్ లేదు", "अभी प्लान नहीं"),
    SUB_INBOX("{0} captured · triage, edit or mark done", "{0} సేవ్ అయ్యాయి · సరిచూడండి, మార్చండి లేదా పూర్తి చేయండి", "{0} सेव हुए · छाँटें, बदलें या पूरा करें"),
    SUB_ASK("Your on-device companion · changes need your approval", "మీ డివైస్‌లోనే ఉండే తోడు · మార్పులకు మీ అనుమతి కావాలి", "आपके डिवाइस पर आपका साथी · बदलाव के लिए आपकी मंज़ूरी चाहिए"),
    SUB_TODAY("Everything else for today", "ఈరోజుకి మిగతావన్నీ", "आज का बाकी सब"),
    SUB_SETTINGS("Appearance, device and storage", "రూపం, డివైస్, స్టోరేజ్", "रूप, डिवाइस और स्टोरेज"),
    SEARCH_VAULT("Search vault", "వాల్ట్‌లో వెతకండి", "वॉल्ट में खोजें"),

    // Common buttons
    C_UNDO("Undo", "రద్దు", "वापस लें"),
    C_OK("OK", "సరే", "ठीक है"),
    C_DISMISS("Dismiss", "తీసేయండి", "हटाएँ"),
    C_ADD("Add", "జోడించు", "जोड़ें"),
    C_CANCEL("Cancel", "వద్దు", "रद्द करें"),
    C_REMOVE("Remove", "తొలగించు", "निकालें"),
    C_CLOSE("Close", "మూసేయండి", "बंद करें"),
    C_CAPTURED("Captured: {0}", "సేవ్ అయ్యింది: {0}", "सेव हुआ: {0}"),
    CAPTURE_PLACEHOLDER("Capture a task… (e.g. Kal 5 baje call)", "టాస్క్ రాయండి… (ఉదా. రేపు 5కి కాల్)", "काम लिखें… (जैसे कल 5 बजे कॉल)"),

    // Now
    NOW_NEXT_ACTION("NEXT ACTION", "తర్వాతి పని", "अगला काम"),
    NOW_DO_THIS("DO THIS NOW", "ఇప్పుడు ఇది చేయండి", "अभी यह करें"),
    NOW_MARK_DONE("Mark done", "పూర్తయింది", "पूरा हुआ"),
    NOW_UP_NEXT("Up next", "తర్వాత", "आगे"),
    NOW_TODAY("TODAY", "ఈరోజు", "आज"),
    NOW_STRIP_NOW("NOW", "ఇప్పుడు", "अभी"),
    NOW_AHEAD("{0} ahead", "ఇంకా {0}", "{0} आगे"),
    NOW_DUE_IN("DUE IN", "ఇంకా సమయం", "बाकी समय"),
    NOW_OVERDUE_BY("OVERDUE BY", "గడువు దాటి", "देर"),
    NOW_ESTIMATE("ESTIMATE", "అంచనా", "अनुमान"),
    NOW_DONE_COUNT("{0}/{1} done", "{0}/{1} పూర్తి", "{0}/{1} पूरे"),
    NOW_MORE_IN_INBOX("+{0} more in Inbox", "ఇన్‌బాక్స్‌లో ఇంకా {0}", "इनबॉक्स में {0} और"),
    NOW_MORE_FOR_TODAY("More for today · {0}", "ఈరోజుకి ఇంకా · {0}", "आज के लिए और · {0}"),
    TODAY_EMPTY_TITLE("Nothing else for today", "ఈరోజుకి ఇంకేమీ లేదు", "आज के लिए और कुछ नहीं"),
    NOW_EMPTY_TITLE("You're clear for now", "ప్రస్తుతానికి ఏమీ లేదు", "अभी कुछ बाकी नहीं"),
    NOW_EMPTY_BODY("Capture something, or open Plan to see your day.", "ఏదైనా రాయండి, లేదా ప్లాన్‌లో మీ రోజు చూడండి.", "कुछ लिखें, या प्लान में अपना दिन देखें।"),

    // Guide (Now): one-tap buttons
    G_START("Start", "మొదలుపెట్టండి", "शुरू करें"),
    G_DONE("Done", "పూర్తయింది", "हो गया"),
    G_SNOOZE("Snooze 30m", "30 ని. తర్వాత", "30 मिनट बाद"),
    G_MOVE_TOMORROW("Move to tomorrow", "రేపటికి మార్చండి", "कल पर करें"),
    G_BREAK("Take a 10-min break", "10 ని. విరామం", "10 मिनट का ब्रेक"),
    G_TAKEN("Taken", "వేసుకున్నాను", "ले ली"),
    G_OPEN_APPROVALS("Review approvals", "అనుమతులు చూడండి", "मंज़ूरियाँ देखें"),
    G_OPEN_PLAN("Open Plan", "ప్లాన్ తెరవండి", "प्लान खोलें"),
    G_WORK_ANYWAY("Work anyway", "అయినా పని చేద్దాం", "फिर भी काम करें"),
    G_CLOSE_OUT("Close the day", "రోజు ముగించండి", "दिन समेटें"),
    G_STUCK("I'm stuck", "సహాయం కావాలి", "मदद चाहिए"),
    G_HIDE_STUCK("Hide next-hour plan", "తర్వాతి గంట ప్లాన్ దాచండి", "अगले घंटे का प्लान छिपाएँ"),
    G_NEXT_HOUR("NEXT HOUR", "తర్వాతి గంట", "अगला घंटा"),
    G_OR("OR", "లేదా", "या"),
    G_SPLIT("Break into 3 subtasks", "3 చిన్న పనులుగా విడదీయండి", "3 छोटे कामों में बाँटें"),
    G_CLOSE_DAY_OVERLINE("CLOSE THE DAY", "రోజు ముగింపు", "दिन का अंत"),
    G_TOMORROW("Tomorrow", "రేపు", "कल"),
    G_PICK_DAY("Pick day", "రోజు ఎంచుకోండి", "दिन चुनें"),
    G_SOMEDAY("Someday", "ఎప్పుడైనా", "कभी बाद में"),
    G_DROP("Drop", "వదిలేయండి", "छोड़ दें"),

    // Plan
    PLAN_EMPTY_TITLE("No day to plan yet", "ఇంకా ప్లాన్ చేయడానికి ఏమీ లేదు", "अभी प्लान करने को कुछ नहीं"),
    PLAN_EMPTY_BODY("Re-plan to build today from your open tasks.", "మిగిలిన టాస్క్‌లతో ఈరోజు ప్లాన్ కోసం మళ్లీ ప్లాన్ నొక్కండి.", "बाकी कामों से आज का प्लान बनाने के लिए दोबारा प्लान करें।"),
    PLAN_MY_DAY("Plan my day", "నా రోజు ప్లాన్ చేయి", "मेरा दिन प्लान करें"),
    PLAN_REPLAN("Re-plan", "మళ్లీ ప్లాన్", "दोबारा प्लान"),
    PLAN_FIXED_EVENT("Fixed event", "స్థిర ఈవెంట్", "तय इवेंट"),
    PLAN_FIXED_EVENT_OVERLINE("FIXED EVENT", "స్థిర ఈవెంట్", "तय इवेंट"),
    PLAN_NEW_FIXED("New fixed event", "కొత్త స్థిర ఈవెంట్", "नया तय इवेंट"),
    PLAN_SELECT_BLOCK("Select a block", "ఒక బ్లాక్ ఎంచుకోండి", "एक ब्लॉक चुनें"),
    PLAN_ENERGY("Energy", "శక్తి", "ऊर्जा"),
    PLAN_ENERGY_NOW("Energy now", "ఇప్పటి శక్తి", "अभी की ऊर्जा"),
    PLAN_NOT_TODAY("Not today", "ఈరోజు కాదు", "आज नहीं"),
    PLAN_ALL_FITS("Everything open fits today.", "మిగిలినవన్నీ ఈరోజు సరిపోతాయి.", "सारे बाकी काम आज हो सकते हैं।"),
    PLAN_SKIP("Skip", "దాటవేయి", "छोड़ें"),

    // Inbox
    INBOX_EMPTY_TITLE("Inbox zero", "ఇన్‌బాక్స్ ఖాళీ", "इनबॉक्स खाली"),
    INBOX_EMPTY_BODY("Everything you capture lands here first.", "మీరు రాసేవన్నీ ముందు ఇక్కడికే వస్తాయి.", "आप जो भी लिखें, पहले यहीं आता है।"),
    INBOX_OVERDUE("Overdue", "గడువు దాటినవి", "देर वाले"),
    INBOX_TODAY("Today", "ఈరోజు", "आज"),
    INBOX_SCHEDULED("Scheduled", "షెడ్యూల్ అయినవి", "तय किए हुए"),
    INBOX_NO_DATE("No date", "తేదీ లేదు", "बिना तारीख"),
    INBOX_DONE("Done", "పూర్తయినవి", "पूरे हुए"),

    // Ask + approvals
    ASK_PLACEHOLDER("Ask anything: remind me tomorrow 5pm to call the bank", "ఏదైనా అడగండి: రేపు సాయంత్రం 5కి బ్యాంక్‌కి కాల్ చేయమని గుర్తుచేయి", "कुछ भी पूछें: कल शाम 5 बजे बैंक को कॉल करना याद दिलाना"),
    ASK_APPROVE("Approve", "సరే, చేయండి", "मंज़ूर"),
    ASK_EDIT("Edit", "మార్చండి", "बदलें"),
    ASK_REJECT("Reject", "వద్దు", "नामंज़ूर"),
    ASK_SAVE_APPROVE("Save & approve", "సేవ్ చేసి అనుమతించండి", "सेव करके मंज़ूर करें"),
    ASK_APPROVE_ALL("Approve all in run", "అన్నీ అనుమతించండి", "सब मंज़ूर करें"),
    ASK_UNDO_APPROVAL("Undo approval", "అనుమతి రద్దు", "मंज़ूरी वापस लें"),

    // Reminders (phone notification actions, Desk tray notices)
    REM_TITLE("VaultFlow reminder", "VaultFlow రిమైండర్", "VaultFlow रिमाइंडर"),
    REM_DUE("Reminder due", "రిమైండర్ సమయం అయ్యింది", "रिमाइंडर का समय हो गया"),
    REM_DONE("Done", "పూర్తయింది", "हो गया"),
    REM_SNOOZE_10M("Snooze 10m", "10 ని. తర్వాత", "10 मिनट बाद"),
    REM_RESCHEDULE("Reschedule", "వేరే సమయం", "समय बदलें"),
    REM_NOTICE("Reminder", "రిమైండర్", "रिमाइंडर"),
    REM_MISSED("Missed reminder", "మిస్ అయిన రిమైండర్", "छूटा हुआ रिमाइंडर"),

    // Settings
    SET_LANGUAGE("Language", "భాష", "भाषा"),
    SET_LANGUAGE_BODY("Menus, buttons and dates. Your tasks stay as you typed them.", "మెనూలు, బటన్లు, తేదీలు. మీ టాస్క్‌లు మీరు రాసినట్లే ఉంటాయి.", "मेनू, बटन और तारीखें। आपके काम वैसे ही रहेंगे जैसे आपने लिखे।"),
    SET_APPEARANCE("Appearance", "రూపం", "रूप"),
    SET_APPEARANCE_BODY("Follow the system, or force light / dark.", "సిస్టమ్ ప్రకారం, లేదా లైట్ / డార్క్.", "सिस्टम के हिसाब से, या लाइट / डार्क।"),
    SET_THEME_SYSTEM("System", "సిస్టమ్", "सिस्टम"),
    SET_THEME_LIGHT("Light", "లైట్", "लाइट"),
    SET_THEME_DARK("Dark", "డార్క్", "डार्क"),
    SET_YOUR_SETUP("Your setup", "మీ సెటప్", "आपका सेटअप"),
    SET_YOUR_SETUP_BODY("Name, language, wake and sleep, work hours, when you're sharpest, starter goals.", "పేరు, భాష, నిద్ర లేచే, పడుకునే సమయం, పని గంటలు, మీరు చురుగ్గా ఉండే సమయం, మొదటి లక్ష్యాలు.", "नाम, भाषा, उठने और सोने का समय, काम के घंटे, आप कब सबसे तेज़ होते हैं, शुरुआती लक्ष्य।"),
    SET_RUN_SETUP("Run setup again", "సెటప్ మళ్లీ చేయండి", "सेटअप फिर से करें"),

    // Onboarding
    OB_STEP("Step {0} of {1}", "{1}లో {0}వ దశ", "{1} में से चरण {0}"),
    OB_ABOUT("Welcome. Let's set you up.", "స్వాగతం. మొదలుపెడదాం.", "स्वागत है। चलिए शुरू करें।"),
    OB_DAY("Your day", "మీ రోజు", "आपका दिन"),
    OB_GOALS("Up to 3 starter goals", "మొదట 3 లక్ష్యాల వరకు", "शुरुआत के लिए 3 लक्ष्य तक"),
    OB_HEALTH("Health basics (optional)", "ఆరోగ్య వివరాలు (మీ ఇష్టం)", "सेहत की बुनियादी जानकारी (वैकल्पिक)"),
    OB_DEVICE("This device", "ఈ డివైస్", "यह डिवाइस"),
    OB_BACK("Back", "వెనక్కి", "पीछे"),
    OB_NEXT("Next", "తర్వాత", "आगे"),
    OB_FINISH("Finish", "పూర్తి చేయండి", "पूरा करें"),
    OB_SKIP("Skip setup", "సెటప్ దాటవేయండి", "सेटअप छोड़ें"),
    OB_SAVING("Saving…", "సేవ్ అవుతోంది…", "सेव हो रहा है…"),

    // Friendly dates (HumanFormat)
    DAY_TODAY("Today", "ఈరోజు", "आज"),
    DAY_TOMORROW("Tomorrow", "రేపు", "कल"),
    DAY_YESTERDAY("Yesterday", "నిన్న", "बीता कल"),
    DAY_OVERDUE("Overdue", "గడువు దాటింది", "समय निकल गया"),
    ;

    fun of(lang: UiLang): String = VfStrings.get(this, lang)
}

/** Compose-free lookup (unit-testable; the Compose side reads the language from `LocalUiLang`). */
object VfStrings {
    /** [key] in [lang]; English when the translation is missing or blank. `{0}`, `{1}`… are replaced by [args]. */
    fun get(key: S, lang: UiLang, vararg args: Any?): String {
        val raw = when (lang) {
            UiLang.EN -> key.en
            UiLang.TE -> key.te
            UiLang.HI -> key.hi
        }?.takeIf { it.isNotBlank() } ?: key.en
        if (args.isEmpty()) return raw
        var out = raw
        args.forEachIndexed { i, a -> out = out.replace("{$i}", a.toString()) }
        return out
    }

    /** Short weekday names, Monday first (ISO order). */
    fun weekdaysShort(lang: UiLang): List<String> = when (lang) {
        UiLang.EN -> listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        UiLang.TE -> listOf("సోమ", "మంగళ", "బుధ", "గురు", "శుక్ర", "శని", "ఆది")
        UiLang.HI -> listOf("सोम", "मंगल", "बुध", "गुरु", "शुक्र", "शनि", "रवि")
    }

    /** Full weekday names, Monday first. */
    fun weekdaysLong(lang: UiLang): List<String> = when (lang) {
        UiLang.EN -> listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        UiLang.TE -> listOf("సోమవారం", "మంగళవారం", "బుధవారం", "గురువారం", "శుక్రవారం", "శనివారం", "ఆదివారం")
        UiLang.HI -> listOf("सोमवार", "मंगलवार", "बुधवार", "गुरुवार", "शुक्रवार", "शनिवार", "रविवार")
    }

    /** Short month names (English) / month names (Telugu, Hindi), January first. */
    fun monthsShort(lang: UiLang): List<String> = when (lang) {
        UiLang.EN -> listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        else -> monthsLong(lang)
    }

    fun monthsLong(lang: UiLang): List<String> = when (lang) {
        UiLang.EN -> listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
        UiLang.TE -> listOf("జనవరి", "ఫిబ్రవరి", "మార్చి", "ఏప్రిల్", "మే", "జూన్", "జులై", "ఆగస్టు", "సెప్టెంబర్", "అక్టోబర్", "నవంబర్", "డిసెంబర్")
        UiLang.HI -> listOf("जनवरी", "फ़रवरी", "मार्च", "अप्रैल", "मई", "जून", "जुलाई", "अगस्त", "सितंबर", "अक्टूबर", "नवंबर", "दिसंबर")
    }
}
