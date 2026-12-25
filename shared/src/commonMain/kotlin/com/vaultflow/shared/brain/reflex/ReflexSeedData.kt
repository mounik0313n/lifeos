package com.vaultflow.shared.brain.reflex

/**
 * Cold-start seed set for the Reflex heads (ARCHITECTURE §13 "seed set of ~300 synthetic labels").
 * Committed as a Kotlin raw string so commonMain can read it on every platform without `java.*`.
 *
 * ALL EXAMPLES ARE SYNTHETIC, written for this project. No real person, account, address or event.
 * Format per line: `kind<TAB>area<TAB>urgent<TAB>text`
 *   kind: t = task, n = note, r = reminder · urgent: 1 = yes, 0 = no
 */
object ReflexSeedData {
    data class Seed(val kind: String, val area: String, val urgent: String, val text: String)

    fun parse(): List<Seed> = TSV.lineSequence()
        .map { it.trimEnd() }
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val p = line.split('\t')
            require(p.size == 4) { "bad seed line: ${p.size} fields" }
            val kind = when (p[0]) { "t" -> "task"; "n" -> "note"; "r" -> "reminder"; else -> error("bad kind ${p[0]}") }
            require(p[1] in ReflexHeads.CLASSES.getValue(ReflexHeads.AREA)) { "bad area ${p[1]}" }
            Seed(kind, p[1], if (p[2] == "1") "yes" else "no", p[3])
        }.toList()

    private const val TSV = """
t	work	0	prepare slides for the quarterly review
t	work	1	send the client proposal today before 5pm
t	work	0	review pull request for the login module
t	work	1	urgent: fix the production build failure
t	work	0	update the project roadmap document
t	work	0	book a meeting room for thursday standup
t	work	1	reply to the manager about the deadline asap
t	work	0	write unit tests for the payment service
t	work	0	clean up the backlog in the tracker
t	work	1	submit the timesheet by tonight
t	work	0	draft the onboarding checklist for new hires
t	work	0	schedule one on one with the team lead
t	work	1	call the vendor immediately about the outage
t	work	0	refactor the reporting module
t	work	0	prepare agenda for monday planning
t	work	1	deadline today: finish the audit report
t	work	0	kal office me presentation ready karna
t	work	0	follow up with design team on mockups
t	work	0	migrate the database scripts to the new server
t	work	1	client escalation, respond right now
n	work	0	note: the release train moves to biweekly next month
n	work	0	idea: automate the weekly status email
n	work	0	meeting notes: team agreed to freeze features in march
n	work	0	the staging server password rotates every 90 days
n	work	0	idea for the product: offline mode for field agents
n	work	0	observation: code reviews are slower on fridays
n	work	0	note: new hire starts on the 15th, needs laptop access
n	work	0	thought: we could merge the two dashboards
n	work	0	retro takeaway: smaller pull requests merge faster
n	work	0	idea: internal talk on testing strategies
r	work	0	remind me to send the weekly report on friday
r	work	1	remind me in 10 minutes to join the client call
r	work	0	reminder: performance review forms due next week
r	work	0	don't forget to renew the software license
r	work	1	remind me at 3pm to submit the invoice to finance
r	work	0	remind me tomorrow morning to check the build
r	work	0	reminder to update the status board on monday
r	work	0	remind me to ask about the training budget
t	health	0	book a dentist appointment
t	health	1	pick up the prescription from the pharmacy today
t	health	0	go for a 30 minute walk in the evening
t	health	0	schedule annual health checkup
t	health	1	call the doctor about the fever right away
t	health	0	buy vitamin d supplements
t	health	0	gym session leg day
t	health	0	meal prep healthy lunches for the week
t	health	1	get the blood test done before noon, fasting
t	health	0	order a new yoga mat
t	health	0	try the 10 minute stretching routine
t	health	0	subah 6 baje running jana
t	health	0	refill the water bottle and drink 3 litres
t	health	1	book an urgent eye checkup, vision blurry
t	health	0	find a physiotherapist near home
n	health	0	note: resting heart rate was lower after a week of walking
n	health	0	idea: track sleep hours in a small log
n	health	0	the dentist said floss twice a day
n	health	0	observation: coffee after 4pm ruins my sleep
n	health	0	note: allergic reaction to the new soap, avoid it
n	health	0	healthy recipe idea: moong dal chilla with spinach
n	health	0	thought: swimming twice a week might help the back pain
n	health	0	note: doctor suggested less sugar for three months
r	health	0	remind me to take the medicine at 9pm
r	health	1	remind me in 30 minutes to take the antibiotic
r	health	0	remind me every morning to drink water
r	health	0	reminder: vaccination booster due next month
r	health	0	don't forget the eye drops before bed
r	health	0	remind me to stretch every two hours
r	health	1	remind me at 8 to check sugar levels before breakfast
r	health	0	remind me sunday to book the gym slot
t	money	0	pay the electricity bill
t	money	1	pay the credit card bill today, last date
t	money	0	file the income tax return
t	money	0	review the monthly budget spreadsheet
t	money	1	transfer rent to the landlord before tonight
t	money	0	compare health insurance plans
t	money	0	cancel the unused streaming subscription
t	money	0	collect the receipts for reimbursement
t	money	1	urgent: dispute the duplicate charge on the card
t	money	0	set up a recurring deposit
t	money	0	check the mutual fund statement
t	money	0	split the dinner bill with friends
t	money	0	mobile recharge karna hai
t	money	1	pay the school fees before the late fine starts tomorrow
t	money	0	update the nominee details at the bank
n	money	0	note: emergency fund should cover six months of expenses
n	money	0	idea: use a separate account for travel savings
n	money	0	the car insurance renews every april
n	money	0	observation: food delivery spending doubled this month
n	money	0	note: the gas bill is usually around twelve hundred
n	money	0	thought: move the fixed deposit to a higher rate
n	money	0	tax tip from the accountant: keep rent receipts
n	money	0	note: warranty card for the fridge is in the blue folder
r	money	0	remind me to pay the internet bill on the 5th
r	money	1	remind me today evening to pay the maid salary
r	money	0	reminder: insurance premium due next week
r	money	0	don't forget to claim the cashback
r	money	0	remind me to check the bank statement on monday
r	money	1	remind me in an hour to transfer money for the deposit
r	money	0	remind me monthly to review subscriptions
r	money	0	remind me to renew the fixed deposit in june
t	home	0	fix the leaking kitchen tap
t	home	1	call the plumber now, bathroom is flooding
t	home	0	buy groceries for the week
t	home	0	clean the balcony and water the plants
t	home	0	repaint the bedroom wall
t	home	1	gas cylinder is empty, book a refill today
t	home	0	get the ac serviced before summer
t	home	0	organise the wardrobe
t	home	0	replace the broken light bulb in the hall
t	home	0	buy a new doormat
t	home	1	urgent: lock is jammed, call the locksmith
t	home	0	doodh aur bread lana
t	home	0	defrost the freezer
t	home	0	donate old clothes
t	home	0	assemble the new bookshelf
t	home	0	take out the recycling on wednesday
n	home	0	note: the wifi router password is on the sticker underneath
n	home	0	idea: put a shoe rack near the door
n	home	0	the electrician recommended copper wiring for the kitchen
n	home	0	note: spare keys are with the neighbour
n	home	0	thought: a small herb garden on the window sill
n	home	0	observation: the water heater takes 15 minutes to warm up
n	home	0	note: inverter battery was replaced in october
n	home	0	idea: label the switch board in the living room
r	home	0	remind me to water the plants every evening
r	home	1	remind me in 20 minutes to turn off the geyser
r	home	0	reminder: society maintenance meeting on saturday
r	home	0	don't forget to collect the parcel from security
r	home	0	remind me to change the water filter next month
r	home	1	remind me at 7pm to take the clothes off the line before rain
r	home	0	remind me to buy dish soap when shopping
r	home	0	remind me friday to clean the fridge
t	learning	0	finish chapter 4 of the kotlin book
t	learning	0	watch the lecture on distributed systems
t	learning	1	submit the course assignment today, closes at midnight
t	learning	0	practice 20 minutes of spanish
t	learning	0	read the paper on retrieval augmented generation
t	learning	0	enroll in the evening photography class
t	learning	1	exam tomorrow, revise the formulas tonight
t	learning	0	solve two algorithm problems
t	learning	0	take notes on the system design video
t	learning	0	buy the reference book for statistics
t	learning	0	set up a study plan for the certification
t	learning	1	register for the workshop, seats close in an hour
t	learning	0	guitar practice for 15 minutes
t	learning	0	finish the online quiz on probability
t	learning	0	hindi typing practice karna
n	learning	0	note: spaced repetition works better than rereading
n	learning	0	idea: write a blog post about what I learned this week
n	learning	0	interesting fact: octopuses have three hearts
n	learning	0	quote from the book: slow is smooth, smooth is fast
n	learning	0	note: the course forum has answers to the week 3 quiz
n	learning	0	idea: teach the basics of sql to a friend
n	learning	0	book recommendation: a short history of nearly everything
n	learning	0	note: lecture 7 explains gradient descent clearly
n	learning	0	thought: learn touch typing before the new job
r	learning	0	remind me to practice vocabulary every night
r	learning	1	remind me in 15 minutes to join the webinar
r	learning	0	reminder: library book due on thursday
r	learning	0	don't forget to download the lecture slides
r	learning	0	remind me sunday to plan next week's study
r	learning	0	remind me to renew the course subscription
r	learning	1	remind me at 6 to start revising for the test
t	social	0	call mom this weekend
t	social	1	wish priya happy birthday today
t	social	0	plan a dinner with college friends
t	social	0	buy a gift for the wedding next month
t	social	0	reply to the family group about the trip
t	social	0	invite neighbours for tea on sunday
t	social	1	rsvp to the party invite by tonight
t	social	0	send photos from the trip to everyone
t	social	0	visit grandparents next weekend
t	social	0	organise a cricket match with the team
t	social	0	write a thank you note to the host
t	social	1	call the cousin back now, missed three calls
t	social	0	dost ko call karna kal
t	social	0	book tickets for the movie with friends
t	social	0	congratulate the friend on the new job
n	social	0	note: arjun likes dark chocolate, gift idea
n	social	0	idea: monthly game night with the neighbours
n	social	0	note: aunt's anniversary is in november
n	social	0	thought: reconnect with school friends
n	social	0	note: the group prefers saturday evenings for meetups
n	social	0	gift idea for dad: a good reading lamp
n	social	0	note: meera is vegetarian, keep in mind for dinner
n	social	0	idea: surprise video call on mom's birthday
r	social	0	remind me to call grandma on sunday
r	social	1	remind me at 8pm to wish the friend on the anniversary
r	social	0	reminder: friend's farewell party on friday
r	social	0	don't forget to return the borrowed book to ravi
r	social	0	remind me to send the wedding gift next week
r	social	1	remind me in 5 minutes to call dad back
r	social	0	remind me to plan the reunion in december
t	personal	0	renew the passport
t	personal	1	passport appointment is today, carry the documents
t	personal	0	clean up the photo gallery on the phone
t	personal	0	update the resume
t	personal	0	plan the weekend trip to the hills
t	personal	0	get a haircut
t	personal	1	license expires tomorrow, renew it today
t	personal	0	back up the laptop to the external drive
t	personal	0	write in the journal
t	personal	0	sort out the email inbox
t	personal	0	buy new running shoes
t	personal	1	collect the courier before the office closes today
t	personal	0	learn to cook biryani this weekend
t	personal	0	declutter the desk drawer
t	personal	0	apply for the address change
t	personal	0	shoes polish karna
n	personal	0	note: my shoe size is 9 in most brands
n	personal	0	idea: a 30 day no social media challenge
n	personal	0	thought: mornings feel better without the phone
n	personal	0	note: the passport copy is in the documents folder
n	personal	0	travel idea: a train trip along the coast
n	personal	0	favourite song list for the road trip
n	personal	0	note: the bike service centre closes at 7
n	personal	0	idea: write a letter to my future self
n	personal	0	movie to watch later: the one about the chess player
r	personal	0	remind me to renew the driving licence in march
r	personal	1	remind me in 10 minutes to leave for the appointment
r	personal	0	reminder: bike service due next week
r	personal	0	don't forget to charge the power bank
r	personal	0	remind me to back up the phone on sunday
r	personal	1	remind me at 9 tonight to pack for the trip
r	personal	0	remind me to journal before bed
t	work	0	prepare the budget forecast for next quarter
t	work	0	archive old project files
t	work	1	fix the broken deployment before the demo this afternoon
t	work	0	read the architecture proposal and comment
t	work	0	set up the new laptop for the intern
n	work	0	note: the api rate limit is 100 requests per minute
r	work	0	remind me to prepare for the interview on wednesday
t	health	0	book a massage for the back pain
t	health	0	cook a salad for dinner
n	health	0	note: 7 hours of sleep feels best
r	health	0	remind me to refill the prescription next week
t	money	0	pay the water bill
t	money	0	open a savings account for the kid
n	money	0	note: loan emi is deducted on the 3rd
r	money	0	remind me to pay the society maintenance on the 10th
t	home	0	call the carpenter to fix the cupboard door
t	home	0	vacuum the living room
n	home	0	note: the plumber's visit charge is 300
r	home	0	remind me to switch off the water pump
t	learning	0	revise the notes from last week's class
t	learning	0	complete the coding exercise on recursion
n	learning	0	note: the best explanation of recursion is in chapter 2
r	learning	0	remind me to review flashcards in the morning
t	social	0	text the neighbour about the parcel
t	social	0	plan a picnic with the cousins
n	social	0	note: rohan's kids love board games
r	social	0	remind me to call the uncle on his birthday
t	personal	0	pick a new book to read
t	personal	0	return the online order that didn't fit
n	personal	0	note: library card number is in the wallet
r	personal	0	remind me to water the bonsai on saturday
t	work	1	asap: send the signed contract to legal
t	health	1	book the covid test today before travel
t	money	1	pay the overdue phone bill now
t	home	1	fridge stopped working, call the repair service today
t	learning	1	hand in the project report by 11 tonight
t	social	1	pick up the friend from the station in 30 minutes
t	personal	1	visa documents due today, print and submit
t	work	0	email the quarterly numbers to the finance team
t	work	0	update the jira tickets after the sprint
n	work	0	note: the client prefers calls after 11am
r	work	0	remind me to log hours before leaving office
t	work	1	server down, restart the service immediately
t	health	0	schedule a session with the nutritionist
n	health	0	idea: cycle to the office twice a week
r	health	0	remind me to wear the knee brace for the run
t	health	0	buy a pulse oximeter
t	health	1	take the child to the paediatrician this morning
t	money	0	renew the car insurance
n	money	0	note: property tax is paid every june
r	money	0	remind me to download the salary slip
t	money	0	ask the bank about the home loan rates
t	money	1	upi payment failed twice, call the bank today
t	home	0	fix the squeaky door hinge
n	home	0	idea: blackout curtains for the bedroom
r	home	0	remind me to get the milk coupons
t	home	0	book the pest control service
t	home	1	water leaking from the ceiling, call the society office now
t	learning	0	read two chapters of the history book
n	learning	0	note: the exam pattern changed to multiple choice
r	learning	0	remind me to submit the reading log on friday
t	learning	0	sign up for the free machine learning course
t	learning	1	quiz opens in 20 minutes, log in now
t	social	0	plan the surprise party for the sister
n	social	0	note: neha moved to a new flat in december
r	social	0	remind me to wish the colleague on the promotion
t	social	0	share the trip expenses sheet with the group
t	social	1	friend is in hospital, visit this evening
t	personal	0	clean the car interior
n	personal	0	idea: try a new cafe every month
r	personal	0	remind me to renew the gym membership
t	personal	0	get passport photos clicked
t	personal	1	flight check in closes in an hour, do it now
n	work	0	thought: pair programming helped the junior dev a lot
n	money	0	observation: electricity bill drops in winter
n	home	0	note: the cooking gas agency number is on the fridge magnet
n	learning	0	idea: join a weekend reading club
n	personal	0	note: favourite tea shop closes on mondays
"""
}
