# Ripple changelog

## v0.14.0

For the computer: Ripple for Linux 0.1.42. Update it with the banner in the app; the parts marked (0.1.42) need it.

- **The monitor tells you** (reported 28 December) (0.1.42). When Claude or OpenCode finishes, or needs an answer, your phone gets a notification, also with Ripple closed and without setting anything up. One switch turns it off
- **It works with OpenCode too** (0.1.42), and the screen is simpler: what each one is doing and last said, a box to answer, Keep it going, and what the computer does when it is finished
- **Files can do what a file manager should** (reported 26 and 27 December): select several, copy and move whole folders, ZIP and unpack (0.1.42), sort, share, save to the phone. The cross leaves Files from anywhere, and the path takes you straight to any folder above
- **Swipe between pictures** in a folder on the computer
- **The computer usage button works** (reported 26 December): processor, memory, graphics, temperature, network and disk
- **Sleeping no longer has to break the Wi-Fi** (reported 29 December) (0.1.42). Some Wi-Fi cards (MediaTek) can hang when the computer wakes. Run `ripple wifi-setup` once on the computer, and the card is switched off properly before sleep and started again after
- "Edit this folder in Scribble" only takes up room in folders with notes. The menu has it for the others
- Shorter menus, and no more cut-off Restart and Shut down buttons
- **Every question and name box follows your look.** Many of them had stock purple buttons, and stayed light in the dark looks

## v0.13.0

For the computer: Ripple for Linux 0.1.41. The remote desktop needs it for the steadiest pointer, but the jumping is fixed with an older one too.

- **Fixed: the remote desktop's cursor jumped around** (reported 24 December). The phone moved its pointer at once, and then the computer's own report of where the pointer had been a moment earlier pulled it back, so every slow connection turned a movement into a fight. The phone now knows which of its movements a report already includes (0.1.41), and with an older computer it ignores reports while you are moving
- **A joystick.** The first button under the picture chooses how to point: **Joystick** (push further to go faster, with buttons for left, hold and right, and a stick for scrolling), **Trackpad**, or **Touch**. A slider sets the speed, and slow movements are finer than quick ones
- Resting a finger on the trackpad no longer starts dragging by accident. Hold still and let go for a right click; the Hold button is for dragging
- **The monitor is an eye in the top bar** instead of a tab, with a number when something is being watched
- **A new monitor screen.** Each Claude has a card: what it is doing, the last thing it said, a box to answer it and buttons for its questions, without opening the terminal. Below that, what happens when it stops: nothing, tell me, or keep it going. "Keep it going" can be changed while it runs: what it says, how often, until when, or until Claude says certain words
- When all of them are finished: tell me, sleep, shut down or run a command, each one tap, with 30 seconds to cancel
- Back closes an open menu again. On Android 13 and later it did nothing

## v0.12.0

For the computer: Ripple for Linux 0.1.40. Update it with the banner in the app; most of this works with an older one too, but the parts marked (0.1.40) need it.

- **Fixed the out-of-memory crash** (reported 24 December). Each change of a terminal's width made room for its whole scrollback at once, every terminal you had looked at kept a cursor timer running that held on to all of its history even after the session ended, and the screen was turned into text again for every bit of output. All open terminals together now stay within a third of the app's memory; the ones you looked at longest ago forget their oldest lines first
- **The phone knows why the computer is gone** (0.1.40). Before it sleeps, shuts down or restarts, the computer tells the phone. The phone says so and stops trying to connect until the computer is back or you ask
- **No more "unreachable" notifications for a computer you aren't using.** Ripple stops looking for a computer it hasn't reached for a day, and only a computer in use has a notification. Ripple's background service stops when nothing is connected
- **Ended sessions stay ended** (0.1.40). Ending a session closes everything in it at once and is saved at once; ending it while disconnected is remembered and done on the next connection
- **The monitor never types over you** (0.1.40). It waits while you have something written in Claude's box and for a minute after your last key, notices when Claude is only waiting for a background job, and presses Enter again if its own words didn't go through
- **A simpler monitor**: one place, with each Claude session's state and two switches, "Tell me when it's done" and "Keep it going". Everything else is under More
- **Remote desktop controls reworked.** Trackpad by default, with Left, Hold, Scroll and Right buttons; two fingers tap for a right click, long press to drag, flick to keep scrolling. A row of shortcuts, Ctrl/Alt/Super that can be locked, full screen, and a short help
- **Files saved to the computer can't get lost.** An edit is kept on the phone until the computer has it. If the file changed there meanwhile, that version is kept beside it
- Wayfinder can search the computer's folders (fast with 0.1.40)

## v0.11.2

The computer keeps Ripple for Linux 0.1.39.

- **Android command line says what it did.** `wd open`, `settings`, `uninstall`, `install`, `open-file`, `share`, `clip`, `notify` and the rest now print a confirmation; an unknown app or command suggests the closest match ("Did you mean memories?"); a missing file says so. `wd help COMMAND` explains one command with an example, and a new shell greets you with how to get help. Command-line editing (arrows, Tab for file names) is switched on explicitly
- **Text files from a computer open in Scribble where they are.** Opening a note from Ripple Files used to leave a copy on the phone each time; Scribble (0.13.4) now edits the file on the computer itself

## v0.11.1

For the computer: Ripple for Linux 0.1.39. The phone app fixes the first three by itself, also with 0.1.38 on the computer.

- **Fixed: new tabs stayed empty.** In 0.11.0 a session started from the phone often never connected: the tab was blank and typing did nothing. If opening a session ever fails now, Ripple tries again instead of leaving it blank
- **Fixed: text in the wrong place in new tabs.** The computer's window opens a hidden tab for a session started on the phone, and the terminal took that tab's small size instead of the phone's
- **Terminals fit the phone by themselves.** The bar above the terminal is gone. A small **Phone / PC** switch at the end of the tabs takes its place: Phone fits the text to the screen, PC shows the computer's whole window with more, smaller text (pinch to zoom in, drag to move around). Each tab remembers its choice
- On Phone, the terminal takes the size of whichever you used last. Typing on the computer gives it that window's size; a tap on the phone makes it fit the phone again. On PC, the phone never changes the size, also while typing (needs 0.1.39)
- Fixed: a size change while a session was still connecting was lost

## v0.11.0

For the computer: Ripple for Linux 0.1.38.

- Typing quickly in remote desktop no longer doubles or drops letters
- **Terminals that are open on the computer look right on the phone.** A terminal has one size, and the phone used to draw output meant for the computer's window into its own narrower one, which broke up OpenCode and other full-screen programs. The phone now shows the computer's window exactly as it is: pinch or tap Whole window to zoom, drag to move around, and type from either side. Opening it on the phone never resizes the computer's window
- **Fit to phone** gives the terminal the phone's size instead, for as long as you want it. A terminal that is only open on the phone fits it by itself
- **Update Ripple on the computer from the phone.** A banner appears when there is a new version, and it is always in the terminal's menu. It shows each step, tries the new version before switching to it, and goes back if something is wrong. Programs in the terminals keep running and the phone reconnects by itself. The first update from 0.1.37 or older still has to restart Ripple once, and it asks before doing so
- `ripple reload` does the same from the command line, and the desktop window's update button uses it
- **Remote desktop is much faster.** Only the parts of the screen that changed are sent, at the size the phone shows them, and the phone confirms each picture, so a slow connection no longer falls further and further behind. Quality drops while much is moving and returns when it stops
- **Zoom that stays sharp**, by pinching or with buttons: the visible part is sent at the computer's full resolution. In trackpad mode the view follows the pointer
- **The keyboard button works**, next to Keys, Windows and zoom in a bar under the picture
- **Windows panel for i3:** go to a workspace, send a window there, focus, move, resize, full screen, float, tabs, close, or open a program. Tapping a window focuses it and zooms to it. Three fingers sideways go to the next workspace
- In trackpad mode, tap and then drag to hold the button, for moving windows and selecting text. Two fingers scroll even when zoomed in
- The connection notification follows the computers you are really connected to. Its list was fixed when it first appeared, and it left out a computer it was still trying to reach

## v0.10.3

- **Choose how the computer sleeps.** Sleep now asks two things:
  - **Check in while asleep:** never, every 5, 10 or 30 minutes, every 1 or 3 hours, or your own number. At each check-in the computer wakes for a few seconds, sees whether you pressed Wake, and goes back to sleep if you didn't. Wake leaves the request on the doorbell relay (encrypted, like a knock), so it works on mobile data and any Wi-Fi, with no other device at home. Fewer check-ins mean fewer wake-ups but a longer wait after Wake
  - **Wake up by itself after:** never, 30 minutes, 1, 2, 4 or 8 hours, or your own number. It sleeps without waking until then
  - With both on Never it is plain sleep, as before. The phone remembers your choice for each computer
- Needs Ripple for Linux 0.1.37 and one setup command on the computer: `ripple wake-setup`. It asks for your password once, to let Ripple set the computer's wake alarm. On the computer, `ripple sleep --every 30 --for 120` does the same, and `ripple status` shows whether it is set up
- A keypress, the power button or wake-on-LAN wakes it for good, as before. Only its own alarm sends it back to sleep
- Sleep no longer warns about a wired network card with no cable in it

## v0.10.2

- **Notes written while you're offline say so, and are sent by themselves.** The note in Scribble and the Notepads screen now say whether this phone is offline or the computer can't be reached, that the note is saved on this phone, and that it goes over once there is a connection. It is sent as soon as the computer is back, even with Ripple and Scribble closed (Android decides exactly when in that case). Needs Scribble 0.13.2
- Notes go to the computer after each pause in typing, instead of up to half a minute later
- Fixed: changing the title of a Ripple note made Ripple lose track of it, so it stopped syncing. The computer's file is now renamed too. Notes that were lost this way are listed in Notepads as "Only on this phone", with a button to send them
- Fixed: if the connection dropped in the middle of syncing a note, Ripple could take that to mean the computer had no such file. If both sides changed, the computer's version is now always kept before yours is sent
- Switching networks is noticed while Ripple is on screen too, not only in the background
- A slow connection or a big transfer is no longer mistaken for a dead one and cut off
- The notification says "Trying to reach" when the computer can't be reached. It said "Connected" the whole time
- Ripple reconnects by itself after Android stopped it to free memory
- Ripple for Linux 0.1.36: phones reconnect about a second after the service restarts (it took 11 to 75 seconds in tests), it keeps trying if its network port is busy at the start instead of staying unreachable, and a phone that knocks during a restart is answered

## v0.10.1

- **Connecting away from home works on more networks.** Over IPv4, neither side knew the address its router or phone carrier shows to the internet, so there was no way through without IPv6 on both ends. Both now look it up (with a public STUN server from Google or Cloudflare, which sees only that some device asked) and tell each other. In a test with a home router and a carrier network in between, 0.10.0 failed every time and this connects in under 2 seconds
- **Retrying no longer makes it worse.** Waiting for the computer's answer took up to 30 requests per attempt, and the doorbell relay refuses requests after about 60. After a few failed attempts the phone could no longer hear an answer. An attempt now takes about 3 requests, and one that fails is repeated
- The computer keeps the way open for 8 seconds instead of 2, repeats an answer that didn't get out, and no longer misses a knock when a check of the relay fails
- Switching between Wi-Fi and mobile data starts a new attempt at once instead of finishing the old one first
- Opening Ripple checks that the connection still works and reconnects within seconds if it doesn't. While Ripple is open it tries again at least every 20 seconds (it could wait 15 minutes before), or every minute after ten failures
- When the computer is on but the network blocks the way, Ripple says that, instead of that the computer may be off or asleep
- In Files, tapping a note in a folder that is kept in sync opens the synced copy in Scribble, so edits go back to the computer
- Update Ripple on the computer too (Ripple for Linux 0.1.35): most of this needs both sides. The computer's journal now says when a phone knocked and why its last attempt failed

## v0.10.0

- **Edit whole computer folders in Scribble.** In Files, open a folder and tap "Edit this folder in Scribble" (or start from Scribble). Ripple keeps a copy on the phone and both sides stay the same: edits on the phone reach the computer in about a second, and changes on the computer reach the phone the same way. Subfolders, empty folders, renames and deletes are included
- **Nothing is lost.** Offline edits are sent on the next connection. A file changed on both sides is kept in both versions, an edit beats a delete, and deleted files go to the computer's Trash (or "Ripple Folders/.trash" on the phone for 30 days). Hidden files, build output (target, node_modules) and files over 25 MB stay on the computer only
- "Notepads and folders" lists the folders being synced. Hold one to stop syncing it
- Replacing a file from the phone keeps its permissions, so a script stays runnable
- Needs Ripple for Linux 0.1.34 on the computer. Scribble can update it for you from the phone

## v0.9.1

- Double-tap a word in any text box to select it, like everywhere else on the phone. Before, a double tap only moved the cursor

## v0.9.0

- **Remote desktop.** Computer › ⋮ › Remote desktop shows the computer's screen and lets you use it from the phone. Tap to click, hold for a right click, drag to drag, two fingers to scroll, pinch to zoom. Switch to Trackpad to move the pointer like a laptop touchpad. A key row has Esc, Tab, Ctrl, Alt, Super, Shift, arrows, Delete, Home/End, Page Up/Down and F1 to F12, and the pencil opens the keyboard for typing. With more than one monitor, one is shown at a time (the arrows button switches, then shows all of them). The picture is only sent when something changes, and the stream stops while Ripple is in the background. Needs Ripple 0.1.33 on the computer (X11 desktops; run `ripple update` there)
- **Notepads stop making duplicates.** Every sync used to save the note as a new file ("Note (2).md", "Note (3).md"...) because the computer never replaced its copy. Now the same file is updated in place. A note you have just made is not sent until you type something, so no more blank notes on the computer
- **Notes live in Ripple's folder.** New notepads and quick notes go to Ripple/notes on the computer. Notepads in the old Notes folder move there by themselves, and the duplicates made so far are moved into a "Duplicates (safe to delete)" folder beside the note, so nothing is lost
- **Terminal can't get stuck pressing Enter.** A keyboard that kept re-sending Enter (seen when a full screen app like Claude switched screens) could make a terminal unusable. Keyboard resets are now limited to one a second, text typed before the terminal is ready is dropped instead of repeated, and a runaway burst of Enters is stopped with a keyboard reset. Pasting several lines still works

## v0.8.1

- **Ripple says why a computer is offline.** The computer's screen and the list now tell apart: this phone is offline, the computer was put to sleep or shut down from the phone, the relay that finds it away from home didn't answer, nothing answered on your network, or a working connection dropped (with the time it dropped)
- When a connected computer drops off while Ripple is closed and can't be reached again, a notification says so and why. It clears itself when the computer is back

## v0.8.0

- **Keep it working, with no count limit.** The Monitor has a No limit choice, so it keeps sending your words until you stop it. Every selected session now gets its own message when it is ready, one session finishing no longer stops the others, and Send now sends to all of them
- **Sessions no longer look ended after the computer restarts Ripple.** Sessions keep their numbers across a restart, the phone reconnects within about 15 seconds instead of a minute, and the terminal picks up where it was. Close on an ended session only closes it on the phone; it never stops a session that is still running on the computer
- Eco mode shows Leave eco mode only when the computer is actually in it, and leaving puts the power profile and brightness back as they were before
- Fixed a crash when Ripple was opened and left again very quickly
- Needs Ripple for Linux 0.1.32 on the computer for the new Monitor and eco features (ripple update)

## v0.7.7

- **Keep it working.** The Monitor can now send words to Claude, not just notify or run a command. When Claude has really finished (sat at its prompt for 20 seconds after working, not at a usage limit, a question, a dialog or an error) Ripple types your message and presses Enter, so a long job carries on while you are away. Pick the words (Polish it, Test everything, Just continue, or your own; several messages separated by a line with --- are used in turn), how many times to stop after, and an optional time limit. It never types while you are typing at the prompt, waits if Claude is at a usage limit and carries on afterwards, and stops (with a notification) if Claude ignores the words three times in a row
- Each keep-working monitor shows how many times it has sent words and when. Send now, Pause or Resume and +10 more are buttons on the monitor, and changing the words or the limit works while it runs
- New commands on the computer: ripple keepgoing, ripple monitors, ripple monitor-send, ripple monitor-pause, ripple monitor-resume and ripple monitor-stop. This needs Ripple for Linux 0.1.31 on the computer (ripple update)

## v0.7.6

- Fixed the thin bright horizontal lines across the moving background: the strips of light were drawn overlapping by a pixel, so every strip edge showed. They now meet exactly and fade smoothly

## v0.7.5

- Fixed: away from home (on a mobile hotspot or another Wi-Fi) the phone could say the computer was off or asleep when it was not. Cause: the computer heard the phone's knock only when its connection to the doorbell relay restarted, so it answered up to five minutes late, long after the phone gave up. The computer now also checks the doorbell every 6 seconds and restarts a quiet connection after 90 seconds. It answered a knock in 2 seconds in the test. This needs Ripple for Linux 0.1.30 on the computer (Ripple updates it itself, or run ripple update)
- Much less battery wasted when the computer can't be reached: Ripple tried again every minute or so for ever. It now backs off: half a minute, then two minutes, then fifteen (thirty with the screen off). Opening Ripple, turning the screen on or changing networks still retries at once

## v0.7.4

- Rows that scroll sideways (chips, filters, tabs) now fade at the edge where there is more, show a small arrow you can tap, and nudge once when first shown, so it is clear there is more to scroll to

## v0.7.3

- Wake sends its wake-up call three times, a moment apart, instead of once. A computer asleep on Wi-Fi only listens now and then, so a single call was easy to miss. (Your computer's Wi-Fi card is set to wake on these calls; waking works best when the computer is asleep, not shut down)

## v0.7.2

- Photos and videos you download from your computer now show up in Memories and other gallery apps straight away. Before, Android sometimes didn't know what kind of file they were, so only file managers like Wayfinder could see them

## v0.7.1

- Much lighter on the battery in the background. Terminal tabs stop streaming as soon as you leave Ripple (a busy program such as Claude redraws many times a second, and the phone was receiving every frame with nobody looking); they catch up with what they missed when you come back. Alerts and the session list still arrive
- With the screen off, Ripple no longer asks the computer for its processor and memory use every 15 seconds, and shared notepads sync when the screen comes back on instead of every half minute
- When a computer can't be reached and the screen is off, Ripple tries again every five minutes instead of every half minute. Turning the screen on, opening Ripple or changing networks still retries straight away
- The Monitor tab and the Notepads screen stop checking with the computer when you leave Ripple. Before, if you left Ripple on the Monitor tab, it kept asking every few seconds all day
- The floating button's computer card is only updated while the screen is on, and catches up the moment it comes on
- The connection to your computer sends a keep-alive every 25 seconds instead of every 12, so the phone's radio can rest between them (Ripple for Linux 0.1.29 does the same from the computer's side)
- The moving background holds still while Battery Saver is on, so it uses next to no power then. It still changes with what the app is doing
- Ripple for Linux 0.1.29: the keep-alive change above. Windows still survive a restart as in 0.1.28

## v0.7.0

- Ripple for Linux 0.1.28: terminal windows come back after the computer restarts even when the shutdown stops their programs before Ripple (before, a window could vanish from the list and not return). Windows you close yourself, or whose program finishes normally, still stay closed
- Output arriving from the computer sends rings through the background; offline or asleep, the water goes still
- The background answers your finger: a tap sends rings out and pops what it lands on, and dragging or scrolling leaves a wake and stirs the scene. Saving, adding, deleting and finishing things send a wave of colour through it, and an error gives a red shudder
- The Monitor tab is redesigned: three clear numbered steps, Claude sessions are picked for you, big choice tiles for what to do when a session finishes, and a Watching now list with each session's state
- Files has a real Back: the arrow and the back gesture return to the folder you were in before (at the same place in the list), an Up button goes to the folder above, and a path bar lets you jump to any folder along the way
- No more "finished" alerts for terminals that never ran anything: typing, resizing and a shell redrawing its prompt no longer count as work (needs Ripple for Linux 0.1.28)
- The animated background now has a picture of its own behind everything: rings spreading like ripples on water. It is faint, so text stays easy to read
- Aqua changes far more through the day: a rose dawn, gold sunrise, turquoise morning, deep azure noon, warm afternoon, orange sunset, violet dusk and a real dark night with the moon shimmering through the water and glowing plankton. Now and then a cloud passes over and the light dims
- Super's space changes with the time of day too: a dark night with brighter stars, a rose dawn, teal morning, cobalt noon and a red and amber sunset
- Opening the app no longer sprays a burst of fast symbols across the background; celebrations are a gentle lift of a few symbols, and only for something you just did

## v0.6.3

- Monitor safety fix: a usage limit message left in the visible conversation is treated as an unconfirmed limit rather than a finished response, even if the live countdown is missing
- Needs Ripple for Linux 0.1.27. Old limit messages may hold up the finish action until they leave the screen

## v0.6.2

- Faster starts for large pictures and videos: the phone fetches smaller pieces first and reads ahead while you watch
- Downloads show progress as data arrives instead of waiting for an entire large segment
- Slow address lookups no longer hold up other connection paths, and the first picture preview no longer waits for sharper previews to be made
- The computer window has an Update & Restart button. It asks before closing running terminal programs and cancelling monitors
- Claude's monitor checks the current status area so old usage limit messages in the transcript are less likely to be mistaken for a current pause
- The computer needs Ripple for Linux 0.1.26 for the computer side of these changes

## v0.6.1

- Monitor on the computer and phone shows computer usage and watches selected sessions. A monitor stays active on the computer when the phone disconnects
- Watch Claude for a visible usage limit or an apparent finished response, or start a command and watch for a successful exit. Choose a notification, sleep, or a command to run. Sleep and commands have a 30 second cancellation countdown
- Claude detection is based on the terminal screen and is not proof that a task succeeded. Automatic continuation is reported only when Claude shows it. Interactive OpenCode turn detection is not included
- Monitors are not restored after the Ripple service restarts. The computer needs Ripple for Linux 0.1.25

## v0.6.0

- Connecting to a computer is much faster: the direct path, the home network check and (away from home) the doorbell now all run at the same time instead of one after another, and when the computer answers the doorbell new attempts go out at once instead of waiting for old ones to retry. At home it connects almost instantly; away from home it usually takes a few seconds instead of 10 to 20
- Picture previews from a computer are ready the moment you open a folder: the computer makes them as soon as the folder is listed (needs Ripple 0.1.24 for Linux, attached to this release)
- The background shows the connection: lively teal when connected, an amber pulse while it looks for the computer, a sleepy blue when it is asleep and grey when it is out of reach
- Ripple 0.1.24 for Linux: the updater no longer reinstalls the same version every few hours, a Ripple started by a command while the service restarts no longer leaves the service restarting over and over, and previews are made ahead of time

## v0.5.4

- Picture and video previews from a computer are made by the computer itself and arrive in passes: a tiny one almost at once, then sharper ones (needs the new Ripple 0.1.23 on the computer; older computers work as before)
- The terminal no longer jumps between sizes when the phone and the desktop window are both open: it follows the window you are using, and a burst of size changes (a keyboard sliding up, a window being dragged) settles before it takes effect

## v0.5.3

- The symbols drifting in the background are smaller and fainter so they no longer crowd text; selected segments and chips are readable in every look (including Super); the warning banner at the top has a solid backing so its text is easy to read

## v0.5.2

- The animated background is now drawn directly on the screen at full sharpness instead of a small picture stretched up, so it is smooth and no longer looks pixelated; the grain over it is much subtler, and long tab names (like Feedback) shrink to fit instead of being cut off

## v0.5.1

- Videos opened from a computer's files play in Memories (Cinema has been merged into it)

## v0.5.0

- New Power and wake screen (the bolt button): every computer's state at a glance, Wake, Sleep, Eco, Lock, Restart and Shut down, and schedules that wake or sleep a computer at set times, kept on the phone so they work wherever you are
- Waking away from home goes through another awake computer of yours; the computer side (restart, shut down, eco mode, wake relay) is in Ripple for Linux 0.1.22, attached to this release
- At night the animated background gets a stronger wash, so text stays easy to read on dark scenes

## v0.4.1

- Each app's animated scene now has its own drifting symbols (maths signs in Abacus, notes in Echo, arrows in Wayfinder and so on), and the scene is a little clearer while text stays easy to read
- Animated backgrounds reworked after your report: they are drawn at a higher resolution and smoothly at 24 frames a second without slowing the app down, and no longer show horizontal lines

## v0.4.0

- Eco mode: the computer stays on and reachable but with the screen off and low power, and Leave eco mode brings it back
- Every app window now has the animated scene behind it, in the app's own colour (for example orange water in Abacus, green in Pulse, purple in Scribble), following your Aqua, Bliss or Super look and the real sunrise and sunset. Motion Reduced shows a still picture and Off turns it off
- Help buttons (?) explain the more confusing settings

## v0.3.2

- Wake: the computer now applies wake-on-LAN to the live network card before it sleeps (wired and Wi-Fi) and reports whether it is really on
- Waking away from home: the phone asks any other awake, connected computer of yours to send the wake-up on its network
- Fixed a gap above the keyboard in screens with a bottom tab bar: the tab bar now steps aside while you type, so you can see what you are writing

## v0.3.1

- Fixed an ended session leaving its tab behind and the Close button doing nothing: ending a session (menu, tab menu) or pressing Close on one that finished now closes its tab at once, selects another session, and tells the computer to drop it

## v0.3.0

- Ripple on the Wonderdesk Launcher's floating button: a card for each computer showing whether it is on, asleep or unreachable, its processor and memory, and what each terminal session is doing, with New session, Lock, Sleep and Disconnect (or Wake and Connect when it is off). Session alerts and files sent to you also appear as cards
- A one-tap Ripple note: the floating button can make a new note in a Ripple notepad (synced to your computer) and open it in Scribble
- Wake the computer from the floating button even when Ripple isn't open

## v0.2.1

- The connection (Disconnect) also shows as a card on the Wonderdesk Launcher's floating button, when it is in use

## v0.2.0

- Notepads: write a note in Scribble and Ripple keeps it in any folder you choose on your computer, in both directions, even while Ripple is closed (menu, Notepads). Put a project's notes in the project folder and they are there when you get home
- Clearer status when a computer can't be reached: "asleep since 14:32" if you put it to sleep from the phone, otherwise "not reachable, last seen 5 min ago", in the list, the title bar and the banner

## v0.1.21

- The top bar now shows how busy your computer is (processor, memory, graphics, temperature); tap it from the menu for the full picture with network, disk and uptime. Turn it off in Settings
- Sleep your computer from the menu, lock it, and wake it again from the phone when you are on the same network (the Wake button appears whenever it is offline)
- The usage figures are now always shown under the top bar, with a small bar for each, and say so plainly when the computer's Ripple is too old to report them. Sleep and lock now explain a failure (an older Ripple on the computer) instead of just showing an error
- Sessions you had open come back by themselves after the computer restarts or the Ripple service updates, in the same folders with the same names
- Copied text is shared both ways between the phone and the computer, with a clipboard history list on the phone (menu, Clipboard history)
- New Features section in Settings to turn off the clipboard sharing, Files button, sleep/lock/wake menu and session tabs
- Terminals started on the phone now open as tabs in the computer's Ripple window straight away, and renames show on both sides (needs the updated Linux app)

## v0.1.19

- Videos and music from your computer open in Cinema or Bliss Player at once and are read as they play, with a bigger read-ahead over several streams

## v0.1.18

- Wayfinder can now open big files from your computer straight in a viewer: the file is read as it plays, so a long video starts at once and you can jump around in it
- Fixed a rare crash where the background connection did not announce itself to Android in time

## v0.1.17

- Files from your computer open much faster: big videos and files start playing at once, read as you watch, instead of downloading the whole file first
- A file you already opened opens instantly next time, and a changed file is fetched again
- Saving and opening big files uses several streams at once and bigger network buffers, so transfers fill the connection sooner
- The computer side can now send just a slice of a file, which makes seeking in a video even snappier once the Linux app is updated

## v0.1.16

- New settings: vibrate on the terminal bell, and cursor shape

## v0.1.15

- New setting: how many lines of scrollback a terminal keeps
- Text size and accent colour chosen in Control Room now apply here
- New Rotate with the phone switch in Settings. Rotates by default

## v0.1.14

- A new icon

## v0.1.13

- A failed connection now says why, so it can be fixed
- Autocorrect switches on by itself inside full-screen apps like chats and stays off at the shell prompt
- The desktop terminal fills its window again when you return to it after using the phone
- Asks for the Nearby devices permission newer Android versions need for computers on the home network

## v0.1.12

- Touch apps that ask for hover tracking now get taps and scrolls. Some terminal apps only turn on that hover mode, which the emulator used to ignore, so taps fell through to the keyboard and swipes sent arrow keys

## v0.1.11

- The file link now streams reads as they arrive so Wayfinder can show progress and cancel mid download. Missing paths still fail fast with the real reason

## v0.1.10

- Tapping in the terminal no longer forces the keyboard when an interactive app uses the mouse. Taps reach menus and lists. Open the keyboard with the keyboard button when typing is needed
- Removed the extra drag handling that turned scrolls into arrow keys. Scrolling the transcript and pinching to zoom work as before
- Wayfinder file opens keep the leading slash on PC paths. A photo in the Ripple folder now opens instead of reporting it as missing

## v0.1.9

- Terminal output now goes out over a single background sender, in order: a slow connection can no longer freeze typing, dragging or tapping
- Terminal scrolling works again: vertical swipes move through the scrollback instead of doing nothing

## v0.1.8

- Wayfinder file opens download to a real file first instead of a pipe, so video players (which must seek) and picky image viewers actually play and show instead of going blank

## v0.1.7

- Downloads no longer fail silently: if the computer can't open a file you now get its real reason instead of a blank viewer

## v0.1.6

- New Terminal setting: keyboard suggestions (autocorrect). Off by default so commands stay exactly as typed; turn it on for prose

## v0.1.5

- Terminal typing: keys typed while offline for over a minute are dropped on reconnect instead of firing stale commands you can no longer see or delete, with a notice
- Cursor drag is sideways-only now, so scrolling the transcript with a vertical swipe no longer sprays arrow keys and fights the scroll
- The paired-computers list now includes each computer's shared Ripple folder path, so Wayfinder can open straight into it

## v0.1.4

- New machine link for Wonderdesk apps: Wayfinder lists paired computers and browses their files by itself, no picker scavenger hunt. It's guarded by a signature permission so only our apps get in
- File provider now honours the columns each caller asks for instead of crashing on subsets

## v0.1.3

- File provider now honours the columns each caller asks for, so Wayfinder lists paired computers and browses their files instead of coming back empty
- New sessions start at the home folder again. The current folder and recents are still one tap away as chips
- Drag anywhere in the terminal to move the cursor, trackpad-style: sideways for left/right, up/down for history or lines. Taps, long-press selection and pinch zoom work as before

## v0.1.2

- Opening Ripple on the phone goes back to the tab you were using on that computer, instead of jumping to the newest one
- A session can never be started by accident: a phone or window asking for a session that's gone now gets told so, instead of a new session being opened
- On the computer, the first Ripple window you open shows all your running sessions (even ones the phone is attached to) instead of starting another one
- `ripple <command> --help` shows the help instead of running "--help" in a new session

## v0.1.1

- New Aqua Glass colours: a deep navy terminal that turns milky blue over your wallpaper (see-through at 88% on Linux with a compositor). It's the new default for the Aqua look instead of plain white; the old white one is still there as Paper
- Fixed: `wd apps` and `wd device` in the Android command line could close straight away

## v0.1.0

- First release: your computer's terminal on your phone. Sessions live on the computer and keep running when the phone disconnects; reopen and the screen is redrawn exactly as it was
- Tabs for several sessions per computer, each showing the program running in it; the desktop window and the phone share the same sessions
- Pair once by scanning a code and comparing six digits; after that both sides only accept each other's exact keys (QUIC, TLS 1.3)
- Works away from home with no accounts or VPN: an encrypted doorbell asks the computer to open a direct path (tested at about 3 seconds over IPv6); at home it connects straight over Wi-Fi
- Full terminal: colours, mouse, full-screen programs (vim, htop, btop, Claude Code), pinch to zoom, extra keys row with Esc, Tab, ⇧Tab, Ctrl, Alt, arrows, Home/End and PgUp/PgDn
- Files: browse the computer from the phone, download and upload with size, speed and time left, "Send to computer" from any app's share menu, and computer files in the Android file picker
- Android command line on the phone, with `wd` for the Wonderdesk suite (apps and versions, device and battery)
- Notifications on the phone when the computer rings the bell or runs `ripple notify`
- Linux: `ripple` command line, a tabbed desktop window, a login service and `ripple update`
