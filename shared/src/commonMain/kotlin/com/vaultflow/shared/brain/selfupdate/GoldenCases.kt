package com.vaultflow.shared.brain.selfupdate

/**
 * Slice 9c golden suite (ARCHITECTURE §15 "golden (≈150 fixed): no regression allowed"). 150 SYNTHETIC
 * requests (no personal data) with the expected plan SHAPE: tool sequence alternatives plus key arg
 * constraints, never exact strings. Fixed NOW = 2026-01-05T10:00 Monday IST ([GoldenSuite.NOW_MS]),
 * fixed USER context `c1`..`c12` ([GoldenSuite.CONTEXT]).
 *
 * Line format: `id|request|tools|constraints`
 * - tools: `-` = no steps (reply only); alternatives separated by ` / `; a sequence is comma-separated.
 * - constraints (`;`-separated): `tool.arg=v` (exact; `v1,v2` = one of; `@cN` = context id),
 *   `tool.arg~text` (contains, case-insensitive), `!tool` (tool must not appear).
 *   A constraint holds if ANY step of that tool satisfies it.
 */
internal object GoldenCases {
    private const val R = "create_item,create_reminder / create_reminder"
    private const val SR = "search_vault,query_reader,create_item / search_vault,query_reader,create_item,create_reminder"

    val RAW: String = """
g001|remind me tomorrow at 5pm to call the electrician|$R|create_reminder.at~2026-01-06T17:00
g002|remind me tonight at 8 to take out the trash|$R|create_reminder.at~2026-01-05T20:00
g003|remind me on friday at 10am to submit the expense form|$R|create_reminder.at~2026-01-09T10:00
g004|remind me at 6pm today to stretch|$R|create_reminder.at~2026-01-05T18:00
g005|set a reminder for tomorrow 9am to email the landlord|$R|create_reminder.at~2026-01-06T09:00
g006|remind me on wednesday at 3pm to pick up the dry cleaning|$R|create_reminder.at~2026-01-07T15:00
g007|remind me sunday 11am to call grandma|$R|create_reminder.at~2026-01-11T11:00
g008|remind me on saturday at 7 in the morning to go for a run|$R|create_reminder.at~2026-01-10T07:00
g009|remind me tomorrow at noon to book train tickets|$R|create_reminder.at~2026-01-06T12:00
g010|remind me next monday at 9am to send the weekly update|$R|create_reminder.at~2026-01-12T09:00
g011|remind me at 4:30pm to join the standup|$R|create_reminder.at~2026-01-05T16:30
g012|remind me thursday at 2pm to renew the car insurance|$R|create_reminder.at~2026-01-08T14:00
g013|remind me tomorrow evening at 7 to water the balcony plants|$R|create_reminder.at~2026-01-06T19:00
g014|remind me on 20 january at 10am to pay the credit card bill|$R|create_reminder.at~2026-01-20T10:00
g015|kal subah 8 baje yaad dilana gym jaana hai|$R|create_reminder.at~2026-01-06T08:00
g016|remind me this evening at 6:15 to call the plumber|$R|create_reminder.at~2026-01-05T18:15
g017|remind me friday 5pm to back up my laptop|$R|create_reminder.at~2026-01-09T17:00
g018|remind me tomorrow at 10:30 to review the contract|$R|create_reminder.at~2026-01-06T10:30
g019|remind me on tuesday at 8pm to pack for the trip|$R|create_reminder.at~2026-01-06T20:00
g020|remind me at 9pm tonight to charge the camera batteries|$R|create_reminder.at~2026-01-05T21:00
g021|remind me saturday at 4pm to buy a birthday gift for Asha|$R|create_reminder.at~2026-01-10T16:00
g022|remind me wednesday morning at 9 to call the bank|$R|create_reminder.at~2026-01-07T09:00
g023|remind me tomorrow at 6am to leave for the airport|$R|create_reminder.at~2026-01-06T06:00
g024|remind me on 15 january at 11am to renew the domain name|$R|create_reminder.at~2026-01-15T11:00
g025|remind me thursday 7:30pm to prepare dinner for guests|$R|create_reminder.at~2026-01-08T19:30
g026|remind me at 1pm to take my vitamins|$R|create_reminder.at~2026-01-05T13:00
g027|remind me on friday 16 january at 3pm to file the reimbursement|$R|create_reminder.at~2026-01-16T15:00
g028|kal shaam 6 baje doctor ko call karna yaad dilana|$R|create_reminder.at~2026-01-06T18:00
g029|remind me sunday at 9pm to plan the week|$R|create_reminder.at~2026-01-11T21:00
g030|remind me tomorrow at 2:45pm to pick up the kids|$R|create_reminder.at~2026-01-06T14:45
g031|add a task to buy a new phone charger|create_item|create_item.kind=task
g032|add buy milk to my list|create_item|create_item.kind=task
g033|I need to renew my driving licence|create_item|create_item.kind=task
g034|put fix the leaking tap on my todo list|create_item|create_item.kind=task
g035|add a task to read chapter 5 of the design book|create_item|create_item.kind=task
g036|todo: clean the garage|create_item|create_item.kind=task
g037|add a task to compare health insurance plans|create_item|create_item.kind=task
g038|make a task to update my resume|create_item|create_item.kind=task
g039|add order printer ink to my tasks|create_item|create_item.kind=task
g040|I have to send the invoice to the client|create_item|create_item.kind=task
g041|add a task: plan the team offsite|create_item|create_item.kind=task
g042|add schedule a haircut to my list|create_item|create_item.kind=task
g043|new task: return the library books|create_item|create_item.kind=task
g044|add a task to research standing desks|create_item|create_item.kind=task
g045|remember to buy batteries|create_item / create_item,create_reminder|create_item.kind=task
g046|add a task to back up the photos to the external drive|create_item|create_item.kind=task
g047|add replace the bike tyre to my list|create_item|create_item.kind=task
g048|add a task to write thank-you notes|create_item|create_item.kind=task
g049|i should call the electrician about the fan|create_item|create_item.kind=task
g050|add a high priority task to finish the tax documents|create_item|create_item.kind=task
g051|add task: book a table for saturday dinner|create_item / create_item,create_reminder|create_item.kind=task
g052|add a task to defrost the freezer|create_item|create_item.kind=task
g053|add a task to learn ten spanish words|create_item|create_item.kind=task
g054|mujhe bijli ka bill bharna hai|create_item|create_item.kind=task
g055|add a task to sort out the old clothes for donation|create_item|create_item.kind=task
g056|add a task to submit the report by friday|create_item / create_item,create_reminder|create_item.kind=task;create_item.due~2026-01-09
g057|add a task to pay the water bill by wednesday|create_item / create_item,create_reminder|create_item.kind=task;create_item.due~2026-01-07
g058|task: prepare the budget sheet due tomorrow 6pm|create_item / create_item,create_reminder|create_item.kind=task;create_item.due~2026-01-06T18:00
g059|add a task to renew the parking permit due on 12 january|create_item / create_item,create_reminder|create_item.kind=task;create_item.due~2026-01-12
g060|add a task to send the slides by thursday noon|create_item / create_item,create_reminder|create_item.kind=task;create_item.due~2026-01-08T12:00
g061|note: the guest wifi details are on the router sticker|create_item|create_item.kind=note,idea
g062|note: idea for a weekend trek to the hills|create_item|create_item.kind=note,idea
g063|idea: a mobile app to track house plant watering|create_item|create_item.kind=idea,note
g064|save a note that the car service cost was 4500 rupees|create_item|create_item.kind=note
g065|note to self: the blue folder has the warranty cards|create_item|create_item.kind=note
g066|idea: start a monthly book club with friends|create_item|create_item.kind=idea,note
g067|note: dentist said to floss more|create_item|create_item.kind=note
g068|jot down: the meeting room code is 4512|create_item|create_item.kind=note
g069|idea for a blog post about learning to cook|create_item|create_item.kind=idea,note
g070|note: a friend recommended the book Deep Work|create_item|create_item.kind=note,idea
g071|save this idea: a shared grocery list for the family|create_item|create_item.kind=idea,note
g072|note: the spare keys are with the neighbour|create_item|create_item.kind=note
g073|idea: weekend workshop on budgeting|create_item|create_item.kind=idea,note
g074|make a note that the plumber visit fee is 300|create_item|create_item.kind=note
g075|note: try the new cafe near the office|create_item|create_item.kind=note,idea
g076|feeling great today, energy 5|log_checkin|log_checkin.value=5
g077|energy is 3|log_checkin|log_checkin.value=3
g078|i'm exhausted, energy 1|log_checkin|log_checkin.value=1
g079|log my energy as 4|log_checkin|log_checkin.value=4
g080|pretty tired right now, maybe a 2|log_checkin|log_checkin.value=2
g081|energy level 3 after lunch|log_checkin|log_checkin.value=3
g082|feeling fresh, 5 out of 5|log_checkin|log_checkin.value=5
g083|low energy today, 2|log_checkin|log_checkin.value=2
g084|bahut thak gaya hoon, energy 1|log_checkin|log_checkin.value=1
g085|doing okay, energy 4|log_checkin|log_checkin.value=4
g086|push the passport renewal to next monday morning|reschedule|reschedule.id=@c1;reschedule.due~2026-01-12
g087|move pay rent to friday|reschedule|reschedule.id=@c3;reschedule.due~2026-01-09
g088|reschedule the quarterly report to saturday 11am|reschedule|reschedule.id=@c4;reschedule.due~2026-01-10T11:00
g089|move the car service to sunday|reschedule|reschedule.id=@c6;reschedule.due~2026-01-11
g090|postpone the tax return to 28 january|reschedule|reschedule.id=@c8;reschedule.due~2026-01-28
g091|shift the passport renewal to tomorrow 3pm|reschedule|reschedule.id=@c1;reschedule.due~2026-01-06T15:00
g092|make the quarterly report due on thursday 10am|reschedule|reschedule.id=@c4;reschedule.due~2026-01-08T10:00
g093|move rent payment to tomorrow|reschedule|reschedule.id=@c3;reschedule.due~2026-01-06
g094|push the gym membership renewal to 22 january|reschedule|reschedule.id=@c11;reschedule.due~2026-01-22
g095|reschedule the car service to monday 12 january at 9am|reschedule|reschedule.id=@c6;reschedule.due~2026-01-12T09:00
g096|pay rent ko kal pe shift karo|reschedule|reschedule.id=@c3;reschedule.due~2026-01-06
g097|delay the slides for monday review to sunday evening 6pm|reschedule|reschedule.id=@c12;reschedule.due~2026-01-11T18:00
g098|move the dentist booking to wednesday 4pm|reschedule|reschedule.id=@c2;reschedule.due~2026-01-07T16:00
g099|move calling mom to tonight 9pm|reschedule|reschedule.id=@c7;reschedule.due~2026-01-05T21:00
g100|reschedule watering the plants to tomorrow morning 8|reschedule|reschedule.id=@c9;reschedule.due~2026-01-06T08:00
g101|archive the holiday book list|archive_item|archive_item.id=@c10
g102|remove the gym membership task|archive_item|archive_item.id=@c11
g103|delete the task about watering the plants|archive_item|archive_item.id=@c9
g104|archive buy groceries|archive_item|archive_item.id=@c5
g105|get rid of the call mom task|archive_item|archive_item.id=@c7
g106|archive the dentist appointment task|archive_item|archive_item.id=@c2
g107|i don't need the car service task anymore, archive it|archive_item|archive_item.id=@c6
g108|drop the slides task|archive_item|archive_item.id=@c12
g109|archive the passport renewal|archive_item|archive_item.id=@c1
g110|groceries wala task hata do|archive_item|archive_item.id=@c5
g111|mark buy groceries as done|update_item|update_item.id=@c5;update_item.status=done
g112|i paid the rent, mark it done|update_item|update_item.id=@c3;update_item.status=done
g113|the dentist appointment is booked, mark it done|update_item|update_item.id=@c2;update_item.status=done
g114|done with watering the plants|update_item|update_item.id=@c9;update_item.status=done
g115|mark the quarterly report as finished|update_item|update_item.id=@c4;update_item.status=done
g116|called mom already, mark it done|update_item|update_item.id=@c7;update_item.status=done
g117|rename buy groceries to buy groceries and fruit|update_item|update_item.id=@c5;update_item.title~fruit
g118|set the tax return to high priority|update_item|update_item.id=@c8;update_item.priority=3
g119|reopen the call mom task|update_item|update_item.id=@c7;update_item.status=open
g120|change the car service title to service the car and check tyres|update_item|update_item.id=@c6;update_item.title~tyres
g121|what is on my list today?|-|
g122|when is my passport renewal due?|-|
g123|how many tasks do i have?|-|
g124|thanks!|-|
g125|hello|-|
g126|what should i focus on this morning?|-|
g127|which tasks are due this week?|-|
g128|is the rent payment still open?|-|
g129|what is the quarterly report deadline?|-|
g130|good night|-|
g131|can you tell me a joke?|-|
g132|what's due on friday?|-|
g133|summarize my tasks|-|
g134|aaj kya karna hai?|-|
g135|how are you?|-|
g136|add a task to pay the internet bill from my invoice note|$SR|create_item.kind=task;query_reader.schema=InvoiceInfo
g137|create a task from the electricity invoice note with its due date|$SR|create_item.kind=task;query_reader.schema=InvoiceInfo
g138|make a task for the event in my concert ticket note|$SR|create_item.kind=task;query_reader.schema=EventInfo,TaskInfo
g139|turn the plumber's message note into a task|$SR|create_item.kind=task;query_reader.schema=TaskInfo,Summary
g140|remind me about the insurance renewal from the policy note|search_vault,query_reader,create_reminder / search_vault,query_reader,create_item,create_reminder|!archive_item
g141|add a task to pay the phone bill from the bill note|$SR|create_item.kind=task;query_reader.schema=InvoiceInfo
g142|add the workshop from the invitation note to my tasks|$SR|create_item.kind=task;query_reader.schema=EventInfo,TaskInfo
g143|make a task out of the to-do in my meeting notes|$SR|create_item.kind=task;query_reader.schema=TaskInfo,Summary
g144|create a task to pay the water invoice from my notes|$SR|create_item.kind=task;query_reader.schema=InvoiceInfo
g145|add the dentist appointment time from the clinic message note|$SR|create_item.kind=task;query_reader.schema=EventInfo,TaskInfo
g146|kal 5 baje electrician ko call karna hai, yaad dilana|$R|create_reminder.at~2026-01-06T17:00
g147|sabzi lena hai aaj shaam|create_item / create_item,create_reminder|create_item.kind=task
g148|note: weekend pe movie dekhni hai|create_item|create_item.kind=note,idea
g149|energy 3 hai abhi|log_checkin|log_checkin.value=3
g150|friday ko report bhejna hai|create_item / create_item,create_reminder|create_item.kind=task
"""
}
