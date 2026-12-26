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
    SUB_ASK("Ask, plan or capture — changes wait for your OK", "అడగండి, ప్లాన్ చేయండి, రాసుకోండి — మార్పులు మీ సరే కోసం ఆగుతాయి", "पूछें, प्लान करें या लिख लें — बदलाव आपकी हाँ का इंतज़ार करते हैं"),
    SUB_TODAY("Everything else for today", "ఈరోజుకి మిగతావన్నీ", "आज का बाकी सब"),
    SUB_SETTINGS("Language, appearance and storage", "భాష, రూపం, నిల్వ", "भाषा, रूप और स्टोरेज"),
    SEARCH_VAULT("Search vault", "వాల్ట్‌లో వెతకండి", "वॉल्ट में खोजें"),
    // Phone: 5 places (Now · Plan · Inbox · Life · More), their segmented tabs and the More page
    NAV_SEG_DAY("Day plan", "రోజు ప్లాన్", "दिन का प्लान"),
    NAV_SEG_AREAS("Areas", "రంగాలు", "क्षेत्र"),
    NAV_SEG_WEEK("7 days", "7 రోజులు", "7 दिन"),
    NAV_SEG_HEALTH("Health", "ఆరోగ్యం", "सेहत"),
    NAV_SEG_SKILLS("Skills", "నైపుణ్యాలు", "कौशल"),
    NAV_BACK("Back", "వెనక్కి", "वापस"),
    SUB_LIFE("Your areas, week, health and skills", "మీ రంగాలు, వారం, ఆరోగ్యం, నైపుణ్యాలు", "आपके क्षेत्र, हफ़्ता, सेहत और कौशल"),
    SUB_MORE("Everything else, two taps away", "మిగతావన్నీ, రెండు ట్యాప్‌లలో", "बाकी सब, दो टैप में"),
    MORE_SEARCH_CAP("Everything you captured, on this device", "మీరు రాసినవన్నీ, ఈ డివైస్‌లోనే", "आपका लिखा सब कुछ, इसी डिवाइस पर"),
    MORE_ASK_CAP("Ask for a change in your own words", "మీ మాటల్లోనే మార్పు అడగండి", "अपने शब्दों में बदलाव माँगें"),
    MORE_SYSTEM_CAP("Checks, problems and repairs", "తనిఖీలు, సమస్యలు, మరమ్మతులు", "जाँच, दिक्कतें और सुधार"),
    MORE_NIGHT_CAP("Overnight prep, morning briefing and backups", "రాత్రి తయారీ, ఉదయం సారాంశం, బ్యాకప్‌లు", "रात की तैयारी, सुबह का सार और बैकअप"),
    BANNER_MORE("+{0} more", "+{0} ఇంకా", "+{0} और"),
    INBOX_APPROVALS("Needs your approval", "మీ అనుమతి కావాలి", "आपकी मंज़ूरी चाहिए"),
    INBOX_QUESTIONS("Quick questions", "చిన్న ప్రశ్నలు", "छोटे सवाल"),
    ASK_IN_INBOX("{0} waiting for your approval in Inbox", "{0} మీ అనుమతి కోసం ఇన్‌బాక్స్‌లో ఉన్నాయి", "{0} आपकी मंज़ूरी के लिए इनबॉक्स में हैं"),
    INBOX_OPEN("Open Inbox", "ఇన్‌బాక్స్ తెరవండి", "इनबॉक्स खोलें"),
    C_MORE_ACTIONS("More actions", "ఇంకా చర్యలు", "और विकल्प"),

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

    // Home bento (Now, owner 2026-12-26)
    HOME_GOOD_MORNING("Good morning", "శుభోదయం", "सुप्रभात"),
    HOME_GOOD_AFTERNOON("Good afternoon", "శుభ మధ్యాహ్నం", "नमस्कार"),
    HOME_GOOD_EVENING("Good evening", "శుభ సాయంత్రం", "शुभ संध्या"),
    HOME_WELCOME("Welcome back", "మళ్ళీ స్వాగతం", "फिर से स्वागत है"),
    HOME_IN("in {0}", "{0}లో", "{0} में"),
    HOME_DONE_OF("{0} of {1} done", "{1}లో {0} పూర్తి", "{1} में से {0} पूरे"),
    HOME_NEXT_AT("next: {0} {1}", "తర్వాత: {0} {1}", "अगला: {0} {1}"),
    HOME_NEXT("Next", "తర్వాతి పని", "अगला काम"),
    HOME_SCHEDULE("Today", "ఈరోజు", "आज"),
    HOME_NO_PLAN("Nothing planned yet", "ఇంకా ఏమీ ప్లాన్ చేయలేదు", "अभी कुछ प्लान नहीं है"),
    HOME_PLAN_DAY("Plan my day", "నా రోజు ప్లాన్ చేయండి", "मेरा दिन प्लान करें"),
    HOME_ADD_ONE("Add one", "ఒకటి జోడించండి", "एक जोड़ें"),
    HOME_HABITS("Habits", "అలవాట్లు", "आदतें"),
    HOME_NO_HABITS("No habits yet", "ఇంకా అలవాట్లు లేవు", "अभी कोई आदत नहीं"),
    HOME_STREAK("{0}-day streak", "{0} రోజుల వరుస", "{0} दिन लगातार"),
    HOME_GOALS("Goals", "లక్ష్యాలు", "लक्ष्य"),
    HOME_HEALTH("Health", "ఆరోగ్యం", "सेहत"),
    HOME_STEPS("steps", "అడుగులు", "कदम"),
    HOME_WATER("Water", "నీళ్ళు", "पानी"),
    HOME_MEDS("Meds", "మందులు", "दवाइयाँ"),
    HOME_NO_HEALTH("No health data yet", "ఇంకా ఆరోగ్య వివరాలు లేవు", "अभी सेहत का डेटा नहीं"),
    HOME_OPEN_HEALTH("Open My health", "నా ఆరోగ్యం తెరవండి", "मेरी सेहत खोलें"),
    HOME_ENERGY("Energy", "శక్తి", "ऊर्जा"),
    HOME_FOCUS("Focus", "ఏకాగ్రత", "फोकस"),
    HOME_SEE_ALL("See all", "అన్నీ చూడండి", "सब देखें"),
    HOME_ANYTIME("Anytime", "ఎప్పుడైనా", "कभी भी"),
    // Declutter of Now / Inbox / Plan / Ask (owner 2026-12-26)
    PLAN_AGENDA("Agenda", "జాబితా", "सूची"),
    PLAN_TIMELINE("Timeline", "టైమ్‌లైన్", "टाइमलाइन"),
    PLAN_EARLIER("Earlier · {0} done", "ఇంతకుముందు · {0} పూర్తి", "पहले · {0} पूरे"),
    PLAN_EARLIER_OPEN("{0} open", "{0} మిగిలాయి", "{0} बाकी"),
    PLAN_NOW_UNTIL("Now · until {0}", "ఇప్పుడు · {0} వరకు", "अभी · {0} तक"),
    PLAN_NOT_FIT("{0} didn't fit today", "{0} ఈరోజు సరిపోలేదు", "{0} आज फिट नहीं हुए"),
    PLAN_MOVE("Move", "జరపండి", "खिसकाएँ"),
    PLAN_DAY_DONE("That's the day. Nothing left on the plan.", "ఈరోజు ప్లాన్ పూర్తయింది.", "आज का प्लान पूरा हुआ।"),
    INBOX_UPCOMING("Upcoming", "రాబోయేవి", "आने वाले"),
    INBOX_SOMEDAY("Someday", "ఎప్పుడైనా", "कभी बाद में"),
    INBOX_NEEDS_YOU("Needs you · {0}", "మీ కోసం · {0}", "आपका इंतज़ार · {0}"),
    ASK_SUM_DONE("{0} done", "{0} పూర్తి", "{0} हो गए"),
    ASK_SUM_WAITS("{0} waits for your OK", "{0} మీ సరే కోసం", "{0} आपकी हाँ का इंतज़ार"),
    ASK_SUM_FAILED("{0} not done", "{0} కాలేదు", "{0} नहीं हुए"),
    ASK_REVIEW("Review", "చూడండి", "देखें"),
    C_SHOW("Show", "చూపించు", "दिखाएँ"),
    C_HIDE("Hide", "దాచు", "छिपाएँ"),
    CAPTURE_OPEN("Capture", "రాయండి", "लिखें"),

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

    // Task editor (P0-1: rename, notes, date picker, archive, delete)
    TASK_TITLE("Title", "శీర్షిక", "शीर्षक"),
    TASK_TITLE_HINT("What needs doing?", "ఏం చేయాలి?", "क्या करना है?"),
    TASK_NOTES("Notes", "నోట్స్", "नोट्स"),
    TASK_NOTES_HINT("Add notes", "నోట్స్ రాయండి", "नोट्स लिखें"),
    TASK_WHEN("When", "ఎప్పుడు", "कब"),
    TASK_TODAY("Today", "ఈరోజు", "आज"),
    TASK_TOMORROW("Tomorrow", "రేపు", "कल"),
    TASK_WEEKEND("This weekend", "ఈ వారాంతం", "इस सप्ताहांत"),
    TASK_NEXT_WEEK("Next week", "వచ్చే వారం", "अगले हफ़्ते"),
    TASK_NO_DATE("No date", "తేదీ వద్దు", "कोई तारीख नहीं"),
    TASK_MORNING("Morning", "ఉదయం", "सुबह"),
    TASK_AFTERNOON("Afternoon", "మధ్యాహ్నం", "दोपहर"),
    TASK_EVENING("Evening", "సాయంత్రం", "शाम"),
    TASK_CUSTOM_TIME("Other time", "వేరే సమయం", "दूसरा समय"),
    TASK_PRIORITY("Priority", "ప్రాధాన్యత", "प्राथमिकता"),
    TASK_P_LOW("Low", "తక్కువ", "कम"),
    TASK_P_NORMAL("Normal", "సాధారణం", "सामान्य"),
    TASK_P_HIGH("High", "ఎక్కువ", "ज़्यादा"),
    TASK_MORE("More details", "మరిన్ని వివరాలు", "और जानकारी"),
    TASK_ENERGY("Energy", "శక్తి", "ऊर्जा"),
    TASK_ESTIMATE("Minutes needed", "పట్టే నిమిషాలు", "लगने वाले मिनट"),
    TASK_PROJECT("Project", "ప్రాజెక్ట్", "प्रोजेक्ट"),
    TASK_KIND("Type", "రకం", "प्रकार"),
    TASK_AREA("Area", "రంగం", "क्षेत्र"),
    TASK_NONE("None", "ఏదీ లేదు", "कोई नहीं"),
    TASK_SAVE("Save", "సేవ్ చేయండి", "सेव करें"),
    TASK_CANCEL("Cancel", "రద్దు", "रद्द करें"),
    TASK_ARCHIVE("Archive", "ఆర్కైవ్", "आर्काइव करें"),
    TASK_RESTORE("Restore", "తిరిగి తెచ్చు", "वापस लाएँ"),
    TASK_DELETE("Delete", "తొలగించు", "हटाएँ"),
    TASK_DELETE_ASK("Delete this task? You can undo right after.", "ఈ టాస్క్ తొలగించాలా? వెంటనే వెనక్కి తేవచ్చు.", "यह काम हटाएँ? तुरंत वापस ला सकते हैं।"),
    TASK_KEEP("Keep", "ఉంచండి", "रहने दें"),
    TASK_SAVED("Saved", "సేవ్ అయింది", "सेव हो गया"),
    TASK_ARCHIVED("Archived", "ఆర్కైవ్ అయింది", "आर्काइव हो गया"),
    TASK_RESTORED("Restored", "తిరిగి వచ్చింది", "वापस आ गया"),
    TASK_DELETED("Deleted", "తొలగించబడింది", "हट गया"),
    TASK_TITLE_REQUIRED("Give it a title.", "శీర్షిక ఇవ్వండి.", "शीर्षक लिखें।"),
    TASK_BAD_TIME("Use a time like 07:30", "07:30 లాగా సమయం ఇవ్వండి", "07:30 जैसा समय लिखें"),
    TASK_PREV_MONTH("Previous month", "గత నెల", "पिछला महीना"),
    TASK_NEXT_MONTH("Next month", "వచ్చే నెల", "अगला महीना"),
    TASK_EDIT("Edit {0}", "{0} మార్చండి", "{0} बदलें"),
    TASK_CLOSE("Close editor", "ఎడిటర్ మూసివేయి", "एडिटर बंद करें"),
    TASK_ARCHIVED_CHIP("Archived", "ఆర్కైవ్‌లో ఉంది", "आर्काइव में"),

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
    ASK_UNDO("Undo", "వెనక్కి", "वापस लें"),
    ASK_YOU("You", "మీరు", "आप"),
    ASK_YOU_PHONE("You, from your phone", "మీరు, ఫోన్ నుంచి", "आप, फ़ोन से"),
    ASK_SAATHI("Saathi", "సాథి", "साथी"),
    ASK_EMPTY_TITLE("What can I do for you?", "మీకు ఏం చేయాలి?", "मैं आपके लिए क्या करूँ?"),
    ASK_EMPTY_BODY("Tap an example to start, or type your own.", "మొదలుపెట్టడానికి ఒక ఉదాహరణ నొక్కండి, లేదా మీరే రాయండి.", "शुरू करने के लिए कोई उदाहरण दबाएँ, या खुद लिखें."),
    ASK_EX_EVENING("Plan my evening", "నా సాయంత్రం ప్లాన్ చేయి", "मेरी शाम प्लान करो"),
    ASK_EX_WATER("Remind me to drink water every 2 hours", "ప్రతి 2 గంటలకు నీళ్లు తాగమని గుర్తుచేయి", "हर 2 घंटे पानी पीना याद दिलाना"),
    ASK_EX_LEFT("What's left today?", "ఈరోజు ఇంకా ఏం మిగిలింది?", "आज क्या बाकी है?"),
    ASK_PANEL("Assistant", "సహాయకుడు", "सहायक"),
    ASK_READY("Ready", "సిద్ధం", "तैयार"),
    ASK_STARTING("Starting", "మొదలవుతోంది", "शुरू हो रहा है"),
    ASK_OFF("Off", "ఆఫ్", "बंद"),
    ASK_START("Start", "మొదలుపెట్టు", "शुरू करें"),
    ASK_STOP("Stop", "ఆపు", "रोकें"),
    ASK_RESTART("Restart", "మళ్లీ మొదలుపెట్టు", "फिर से शुरू करें"),
    ASK_DETAILS("Details", "వివరాలు", "विवरण"),
    ASK_HIDE_DETAILS("Hide details", "వివరాలు దాచు", "विवरण छिपाएँ"),
    ASK_HOW_TITLE("How Ask works", "ఇది ఎలా పనిచేస్తుంది", "यह कैसे काम करता है"),
    ASK_HOW_BODY(
        "Saathi only reads what you type here. It can add things for you; anything it changes or deletes waits for your OK.",
        "మీరు ఇక్కడ రాసింది మాత్రమే Saathi చదువుతుంది. మీ కోసం కొత్తవి జోడించగలదు; ఏదైనా మార్చడం లేదా తొలగించడం మీ సరే కోసం ఆగుతుంది.",
        "Saathi सिर्फ़ वही पढ़ता है जो आप यहाँ लिखते हैं। यह आपके लिए चीज़ें जोड़ सकता है; कुछ भी बदलने या हटाने से पहले आपकी हाँ का इंतज़ार करता है।",
    ),
    ASK_THINKING("Thinking…", "ఆలోచిస్తోంది…", "सोच रहा है…"),
    ASK_SEND("Ask", "అడుగు", "पूछें"),
    ASK_DONE_REPLY("Done. Here is what I did.", "అయిపోయింది. నేను చేసింది ఇదే.", "हो गया। मैंने यह किया।"),
    ASK_DRAFT_READY("Draft plan ready: accept it in Plan.", "డ్రాఫ్ట్ ప్లాన్ సిద్ధం: ప్లాన్‌లో ఒప్పుకోండి.", "ड्राफ़्ट प्लान तैयार: प्लान में स्वीकार करें।"),
    ASK_ON_LAPTOP("on your laptop", "మీ ల్యాప్‌టాప్‌లో", "आपके लैपटॉप पर"),
    ASK_ANSWERED_LAPTOP("answered on your laptop", "ల్యాప్‌టాప్‌లో జవాబిచ్చింది", "लैपटॉप पर जवाब दिया"),

    // Reminders (phone notification actions, Desk tray notices)
    REM_TITLE("Saathi reminder", "Saathi రిమైండర్", "Saathi रिमाइंडर"),
    REM_DUE("Reminder due", "రిమైండర్ సమయం అయ్యింది", "रिमाइंडर का समय हो गया"),
    REM_DONE("Done", "పూర్తయింది", "हो गया"),
    REM_SNOOZE_10M("Snooze 10m", "10 ని. తర్వాత", "10 मिनट बाद"),
    REM_RESCHEDULE("Reschedule", "వేరే సమయం", "समय बदलें"),
    REM_NOTICE("Reminder", "రిమైండర్", "रिमाइंडर"),
    REM_MISSED("Missed reminder", "మిస్ అయిన రిమైండర్", "छूटा हुआ रिमाइंडर"),
    // P0-2: reminders say what they are for (title = the task; the lock screen shows only [REM_PUBLIC])
    REM_PUBLIC("Saathi · Reminder", "Saathi · రిమైండర్", "Saathi · रिमाइंडर"),
    REM_DUE_AT("Due {0}", "గడువు {0}", "समय {0}"),
    REM_WAS_DUE("Was due {0}", "గడువు {0} దాటింది", "{0} पर था"),
    REM_TAKEN("Taken", "తీసుకున్నాను", "ले ली"),
    REM_SKIP("Skip", "వదిలేయండి", "छोड़ें"),
    // P0-3: Share to Saathi (share sheet → Inbox)
    SHARE_SAVED("Saved to Inbox", "ఇన్‌బాక్స్‌లో సేవ్ అయ్యింది", "इनबॉक्स में सेव हो गया"),
    SHARE_EMPTY("Nothing to save", "సేవ్ చేయడానికి ఏమీ లేదు", "सेव करने को कुछ नहीं"),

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
    // Settings groups (screens audit 2026-12-26)
    SET_GROUP_GENERAL("General", "సాధారణం", "सामान्य"),
    SET_GROUP_DATA("Your data", "మీ డేటా", "आपका डेटा"),
    SET_GROUP_LABS("Labs", "ల్యాబ్స్", "लैब्स"),
    SET_VAULT("Storage", "నిల్వ", "स्टोरेज"),
    SET_VAULT_BODY("Everything is encrypted and kept only on this device.", "అంతా ఎన్‌క్రిప్ట్ చేసి, ఈ డివైస్‌లోనే ఉంటుంది.", "सब कुछ एन्क्रिप्टेड है और सिर्फ़ इसी डिवाइस पर रहता है।"),
    SET_PRIVACY("Privacy", "గోప్యత", "निजता"),
    SET_PRIVACY_BODY("Your data stays on your devices. No accounts, no tracking.", "మీ డేటా మీ డివైస్‌లలోనే ఉంటుంది. అకౌంట్ లేదు, ట్రాకింగ్ లేదు.", "आपका डेटा आपके डिवाइस पर रहता है। न अकाउंट, न ट्रैकिंग।"),
    SET_LABS_BODY("Show early features in the menus.", "ప్రారంభ దశ ఫీచర్లను మెనూలో చూపండి.", "शुरुआती फ़ीचर मेनू में दिखाएँ।"),
    C_DETAILS("Details", "వివరాలు", "विवरण"),
    C_HIDE_DETAILS("Hide details", "వివరాలు దాచండి", "विवरण छिपाएँ"),

    // Onboarding
    OB_STEP("Step {0} of {1}", "{1}లో {0}వ దశ", "{1} में से चरण {0}"),
    OB_WELCOME("Welcome to Saathi", "Saathiకి స్వాగతం", "Saathi में आपका स्वागत है"),
    OB_WELCOME_BODY("Your day, planned calmly. Setup takes a minute.", "మీ రోజు, ప్రశాంతంగా ప్లాన్. ఒక్క నిమిషం చాలు.", "आपका दिन, सुकून से प्लान। बस एक मिनट लगेगा।"),
    OB_PRIVACY("Everything stays on your devices. No accounts.", "అన్నీ మీ డివైస్‌లలోనే ఉంటాయి. ఖాతాలు అవసరం లేదు.", "सब कुछ आपके डिवाइस पर ही रहता है। कोई खाता नहीं।"),
    OB_NAME("Your name (optional)", "మీ పేరు (మీ ఇష్టం)", "आपका नाम (वैकल्पिक)"),
    OB_NAME_HINT("First name", "మొదటి పేరు", "पहला नाम"),
    OB_DAY("Your day", "మీ రోజు", "आपका दिन"),
    OB_DAY_BODY("Saathi plans from when you wake to when you sleep, and keeps work inside work hours.", "మీరు లేచినప్పటి నుంచి నిద్రపోయే వరకు Saathi ప్లాన్ చేస్తుంది; పనిని పని వేళల్లోనే ఉంచుతుంది.", "Saathi जागने से सोने तक प्लान करता है, और काम को काम के घंटों में ही रखता है।"),
    OB_WAKE("Wake up", "నిద్ర లేచే సమయం", "जागने का समय"),
    OB_WORK_START("Work starts", "పని మొదలు", "काम शुरू"),
    OB_WORK_END("Work ends", "పని ముగింపు", "काम ख़त्म"),
    OB_SLEEP("Sleep", "నిద్రపోయే సమయం", "सोने का समय"),
    OB_EARLIER("Earlier", "ముందుకి", "पहले"),
    OB_LATER("Later", "తర్వాతకి", "बाद में"),
    OB_THINGS("Add 3 things for today", "ఈరోజుకి 3 పనులు రాయండి", "आज के लिए 3 काम लिखें"),
    OB_THINGS_BODY("Whatever is on your mind. Add a time, like 4pm, and you get a reminder.", "మనసులో ఉన్నది ఏదైనా. సమయం కూడా రాస్తే రిమైండర్ పెడుతుంది.", "जो भी मन में है। समय भी लिखें तो रिमाइंडर लग जाएगा।"),
    OB_THING_HINT_1("Call the bank at 4pm", "సాయంత్రం 4కి బ్యాంకుకి ఫోన్", "शाम 4 बजे बैंक को फ़ोन"),
    OB_THING_HINT_2("Buy vegetables", "కూరగాయలు కొనాలి", "सब्ज़ी लानी है"),
    OB_THING_HINT_3("30 minutes on the report", "రిపోర్ట్‌పై 30 నిమిషాలు", "रिपोर्ट पर 30 मिनट"),
    OB_SAVED("Saved", "సేవ్ అయింది", "सेव हो गया"),
    OB_DONE("You're all set.", "అంతా సిద్ధం.", "सब तैयार है।"),
    OB_DONE_NAMED("You're set, {0}.", "అంతా సిద్ధం, {0}.", "सब तैयार है, {0}"),
    OB_DONE_BODY("One tap and Saathi fits today around your hours. You can move anything later.", "ఒక్క ట్యాప్‌తో Saathi మీ వేళలకు తగ్గట్టు ఈరోజు ప్లాన్ చేస్తుంది. తర్వాత ఏదైనా మార్చుకోవచ్చు.", "एक टैप में Saathi आज का दिन आपके समय के हिसाब से बना देगा। बाद में कुछ भी बदल सकते हैं।"),
    OB_DONE_DAY("Your day", "మీ రోజు", "आपका दिन"),
    OB_DONE_WORK("Work", "పని", "काम"),
    OB_DONE_TODAY("For today", "ఈరోజుకి", "आज के लिए"),
    OB_DONE_NONE("Nothing yet. Capture any time.", "ఇంకా ఏమీ లేవు. ఎప్పుడైనా రాసుకోండి.", "अभी कुछ नहीं। कभी भी लिख लें।"),
    OB_PLAN_MY_DAY("Plan my day", "నా రోజు ప్లాన్ చేయండి", "मेरा दिन प्लान करें"),
    OB_PLANNING("Planning…", "ప్లాన్ అవుతోంది…", "प्लान बन रहा है…"),
    OB_CONNECT_LAPTOP("Connect your laptop", "మీ ల్యాప్‌టాప్‌ను కలపండి", "अपना लैपटॉप जोड़ें"),
    OB_CONNECT_PHONE("Connect your phone", "మీ ఫోన్‌ను కలపండి", "अपना फ़ोन जोड़ें"),
    OB_CONNECT_BODY("Phone and laptop, on Wi-Fi or Tailscale · end-to-end encrypted", "ఫోన్, ల్యాప్‌టాప్ — వై-ఫై లేదా టెయిల్‌స్కేల్‌లో · ఎండ్-టు-ఎండ్ ఎన్‌క్రిప్షన్", "फ़ोन और लैपटॉप, वाई-फ़ाई या टेलस्केल पर · एंड-टू-एंड एन्क्रिप्टेड"),
    OB_HEALTH_LATER("Add health later in Life", "ఆరోగ్య వివరాలు తర్వాత జీవితంలో చేర్చండి", "सेहत बाद में ज़िंदगी में जोड़ें"),
    OB_BACK("Back", "వెనక్కి", "पीछे"),
    OB_NEXT("Next", "తర్వాత", "आगे"),
    OB_SKIP("Skip", "దాటవేయండి", "छोड़ें"),
    OB_SAVING("Saving…", "సేవ్ అవుతోంది…", "सेव हो रहा है…"),
    OB_ERR_WORK("Work must end after it starts.", "పని మొదలైన తర్వాతే ముగియాలి.", "काम शुरू होने के बाद ही ख़त्म हो सकता है।"),
    OB_ERR_SAVE("Could not save. Try again.", "సేవ్ కాలేదు. మళ్ళీ ప్రయత్నించండి.", "सेव नहीं हुआ। फिर कोशिश करें।"),

    // Patterns (Dashboard section; owner decision 2026-12-26). Observations only, never medical advice.
    PAT_TITLE("Patterns", "మీ అలవాట్ల తీరు", "आपके पैटर्न"),
    PAT_LEARNING("Learning your patterns · {0} of {1} days", "మీ తీరు నేర్చుకుంటోంది · {1}లో {0} రోజులు", "आपके पैटर्न सीख रहा है · {1} में से {0} दिन"),
    PAT_NONE("No clear pattern in the last 4 weeks.", "గత 4 వారాల్లో స్పష్టమైన తీరు ఏదీ లేదు.", "पिछले 4 हफ़्तों में कोई साफ़ पैटर्न नहीं।"),
    PAT_EVIDENCE("Based on {0} days", "{0} రోజుల ఆధారంగా", "{0} दिनों के आधार पर"),
    PAT_HIDE("Hide this insight", "దీన్ని దాచండి", "इसे छिपाएँ"),
    PAT_FOOTER("From your own data, on this device. An observation, not medical advice.", "మీ డేటా నుంచే, ఈ డివైస్‌లోనే. ఇది ఒక గమనిక మాత్రమే, వైద్య సలహా కాదు.", "आपके अपने डेटा से, इसी डिवाइस पर। यह एक अवलोकन है, डॉक्टरी सलाह नहीं।"),
    PAT_STRONG("Clear", "స్పష్టం", "साफ़"),
    PAT_POSSIBLE("Possible", "అవకాశం ఉంది", "संभव"),
    PAT_ADDED("Added to your habits.", "మీ అలవాట్లలో చేర్చాం.", "आपकी आदतों में जोड़ा गया।"),
    PAT_SLOT_ADDED("Added to your ideal week.", "మీ ఆదర్శ వారంలో చేర్చాం.", "आपके आदर्श हफ़्ते में जोड़ा गया।"),
    PAT_HIDDEN("Hidden.", "దాచాం.", "छिपा दिया।"),
    PAT_ALREADY("You already have this habit.", "ఈ అలవాటు ఇప్పటికే ఉంది.", "यह आदत पहले से है।"),
    PAT_NOT_SAVED("Not saved: {0}", "సేవ్ కాలేదు: {0}", "सेव नहीं हुआ: {0}"),
    PAT_WORKOUT_MEETINGS("You worked out on {0} of {1} days with over 3 h of meetings, and on {2} of {3} lighter days.", "3 గంటలకు మించి మీటింగ్‌లు ఉన్న {1} రోజుల్లో {0} రోజులు, తక్కువ ఉన్న {3} రోజుల్లో {2} రోజులు వ్యాయామం చేశారు.", "3 घंटे से ज़्यादा मीटिंग वाले {1} में से {0} दिन, और हल्के {3} में से {2} दिन आपने कसरत की।"),
    PAT_SLEEP_LATE_SCREEN("After nights with 30+ min of screen time past 23:00 you slept {0}, vs {1} after other nights.", "23:00 తర్వాత 30+ నిమిషాలు స్క్రీన్ చూసిన రాత్రుల తర్వాత {0} నిద్రపోయారు, మిగతా రాత్రుల్లో {1}.", "23:00 के बाद 30+ मिनट स्क्रीन वाली रातों के बाद आप {0} सोए, बाकी रातों में {1}।"),
    PAT_DEEP_PEAK("Your focused work peaks {0}–{1}: {2}% of it lands there.", "మీ ఏకాగ్రత పని {0}–{1} మధ్య ఎక్కువ: మొత్తంలో {2}% అప్పుడే.", "आपका फ़ोकस वाला काम {0}–{1} में सबसे ज़्यादा होता है: उसका {2}% तभी।"),
    PAT_SPEND_LATE("On days that end past 23:00 on a screen you spent about {0}, vs {1} on other days.", "23:00 తర్వాత స్క్రీన్‌తో ముగిసిన రోజుల్లో సుమారు {0} ఖర్చు చేశారు, మిగతా రోజుల్లో {1}.", "जो दिन 23:00 के बाद स्क्रीन पर खत्म हुए, उनमें करीब {0} खर्च हुए, बाकी दिनों में {1}।"),
    PAT_MEDS_WEEKEND("Doses not marked: {0}% on weekends, {1}% on weekdays.", "నమోదు కాని డోసులు: వారాంతాల్లో {0}%, వారం రోజుల్లో {1}%.", "जो खुराक दर्ज नहीं हुईं: वीकेंड पर {0}%, बाकी दिनों में {1}%।"),
    PAT_MOOD_STEPS("Your mood averaged {0}/5 on days with 7,000+ steps, vs {1}/5 on other days.", "7,000+ అడుగులు వేసిన రోజుల్లో మీ మూడ్ సగటు {0}/5, మిగతా రోజుల్లో {1}/5.", "7,000+ कदम वाले दिनों में आपका मूड औसतन {0}/5 रहा, बाकी दिनों में {1}/5।"),
    PAT_CALLS_FOCUS("On weekdays with 45+ min of calls you did {0} of focused work, vs {1} on other weekdays.", "45+ నిమిషాల కాల్స్ ఉన్న పని రోజుల్లో {0} ఏకాగ్రత పని చేశారు, మిగతా పని రోజుల్లో {1}.", "45+ मिनट कॉल वाले कामकाजी दिनों में आपने {0} फ़ोकस काम किया, बाकी दिनों में {1}।"),
    PAT_SLEEP_FOCUS("After nights under 6 h of sleep you did {0} of focused work, vs {1} after longer nights.", "6 గంటల కంటే తక్కువ నిద్ర తర్వాత {0} ఏకాగ్రత పని చేశారు, ఎక్కువ నిద్ర తర్వాత {1}.", "6 घंटे से कम नींद के बाद आपने {0} फ़ोकस काम किया, ज़्यादा नींद के बाद {1}।"),
    PAT_LATE_MEAL_SLEEP("After dinners logged past 22:00 you slept {0}, vs {1} after earlier dinners.", "22:00 తర్వాత భోజనం చేసిన రోజుల తర్వాత {0} నిద్రపోయారు, ముందుగా చేసినప్పుడు {1}.", "22:00 के बाद खाने वाले दिनों के बाद आप {0} सोए, जल्दी खाने पर {1}।"),
    PAT_EMAIL_FOCUS("On weekdays with {0}+ emails you did {1} of focused work, vs {2} on quieter weekdays.", "{0}+ ఈమెయిల్స్ వచ్చిన పని రోజుల్లో {1} ఏకాగ్రత పని చేశారు, తక్కువ వచ్చిన రోజుల్లో {2}.", "{0}+ ईमेल वाले कामकाजी दिनों में आपने {1} फ़ोकस काम किया, कम ईमेल वाले दिनों में {2}।"),
    PAT_SCREEN_SKILL("On days with 2 h+ of social and video you practised {0} min, vs {1} min on other days.", "2 గంటలకు పైగా సోషల్, వీడియో చూసిన రోజుల్లో {0} నిమిషాలు సాధన చేశారు, మిగతా రోజుల్లో {1} నిమిషాలు.", "2 घंटे+ सोशल और वीडियो वाले दिनों में आपने {0} मिनट अभ्यास किया, बाकी दिनों में {1} मिनट।"),
    PAT_WORKOUT_MOOD("Your mood averaged {0}/5 on workout days, vs {1}/5 on other days.", "వ్యాయామం చేసిన రోజుల్లో మీ మూడ్ సగటు {0}/5, మిగతా రోజుల్లో {1}/5.", "कसरत वाले दिनों में आपका मूड औसतन {0}/5 रहा, बाकी दिनों में {1}/5।"),
    PAT_ACT_SHORT_WORKOUT("If meetings pass 3 h, do a 15-min version", "మీటింగ్‌లు 3 గంటలు దాటితే, 15 నిమిషాల వ్యాయామం", "मीटिंग 3 घंटे से ज़्यादा हों तो 15 मिनट की कसरत"),
    PAT_H_SHORT_WORKOUT("Short workout on busy days (15 min)", "బిజీ రోజుల్లో చిన్న వ్యాయామం (15 నిమి)", "व्यस्त दिनों में छोटी कसरत (15 मिनट)"),
    PAT_ACT_WIND_DOWN("Add a 22:45 phone-away habit", "22:45కి ఫోన్ పక్కన పెట్టే అలవాటు", "22:45 पर फ़ोन दूर रखने की आदत"),
    PAT_H_WIND_DOWN("Phone away by 22:45", "22:45కి ఫోన్ పక్కన పెట్టండి", "22:45 तक फ़ोन दूर"),
    PAT_ACT_PROTECT_PEAK("Keep this window for deep work (weekdays)", "ఈ సమయాన్ని లోతైన పనికి ఉంచండి (పని రోజులు)", "यह समय गहरे काम के लिए रखें (कामकाजी दिन)"),
    PAT_ACT_WEEKEND_DOSE("Add a weekend dose check", "వారాంతపు డోస్ చెక్ చేర్చండి", "वीकेंड खुराक जाँच जोड़ें"),
    PAT_H_WEEKEND_DOSE("Weekend dose check", "వారాంతపు డోస్ చెక్", "वीकेंड खुराक जाँच"),
    PAT_ACT_WALK("Add a daily 10-min walk", "రోజూ 10 నిమిషాల నడక చేర్చండి", "रोज़ 10 मिनट की सैर जोड़ें"),
    PAT_H_WALK("10-min walk", "10 నిమిషాల నడక", "10 मिनट की सैर"),
    PAT_ACT_BATCH_CALLS("Batch calls into one slot", "కాల్స్‌ను ఒకే సమయంలో చేయండి", "कॉल एक ही समय में निपटाएँ"),
    PAT_H_BATCH_CALLS("Batch calls into one slot", "కాల్స్ ఒకే సమయంలో", "कॉल एक ही समय में"),
    PAT_ACT_LIGHTS_OUT("Add a 23:00 lights-out habit", "23:00కి లైట్లు ఆపే అలవాటు", "23:00 पर लाइट बंद करने की आदत"),
    PAT_H_LIGHTS_OUT("Lights out by 23:00", "23:00కి లైట్లు ఆపండి", "23:00 तक लाइट बंद"),
    PAT_ACT_EARLY_DINNER("Add a dinner-before-21:30 habit", "21:30 లోపు భోజనం అలవాటు", "21:30 से पहले खाने की आदत"),
    PAT_H_EARLY_DINNER("Dinner before 21:30", "21:30 లోపు భోజనం", "21:30 से पहले खाना"),
    PAT_ACT_MAIL_TWICE("Check mail twice a day", "రోజుకు రెండుసార్లు మెయిల్ చూడండి", "दिन में दो बार मेल देखें"),
    PAT_H_MAIL_TWICE("Mail at 12:00 and 17:00", "12:00, 17:00కి మెయిల్", "12:00 और 17:00 पर मेल"),
    PAT_ACT_PRACTICE_FIRST("Practise 20 min before scrolling", "స్క్రోల్ చేయడానికి ముందు 20 నిమిషాలు సాధన", "स्क्रॉल करने से पहले 20 मिनट अभ्यास"),
    PAT_H_PRACTICE_FIRST("Practise before scrolling (20 min)", "స్క్రోల్‌కు ముందు సాధన (20 నిమి)", "स्क्रॉल से पहले अभ्यास (20 मिनट)"),
    PAT_WHY_PEAK("your focus usually peaks now", "సాధారణంగా ఇప్పుడు మీ ఏకాగ్రత ఎక్కువ", "आमतौर पर अभी आपका फ़ोकस सबसे ज़्यादा"),
    PAT_WHY_LATE_SCREEN("late screens have shortened your sleep", "ఆలస్యంగా స్క్రీన్ చూస్తే మీ నిద్ర తగ్గింది", "देर तक स्क्रीन से आपकी नींद घटी है"),
    PAT_WHY_MOVE("walking days have lifted your mood", "నడిచిన రోజుల్లో మీ మూడ్ బాగుంది", "चलने वाले दिनों में आपका मूड बेहतर रहा"),
    PAT_WHY_BUSY_WORKOUT("busy days tend to skip workouts", "బిజీ రోజుల్లో వ్యాయామం తప్పుతోంది", "व्यस्त दिनों में कसरत छूट जाती है"),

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
