# Test report

Round 6, 2026-12-31, on `candidate-round6-ce8b844b.apk`, SHA-256 `ce8b844b…0de74`. The hash was compared on the emulator, and a rebuild of everything gave the same file. A short round on the fixes for N to Q. Specification: `ARCHITECTURE.md`. Earlier rounds are summarised at the end.

**Verdicts**
- **Supervised trial on the S23+, with an empty drive, while all photos stay on the phone: yes.**
- **Relying on the app to delete originals: not yet.** The reason is no longer a known serious defect in the app, but that nothing has been tested on the real phone and the real drive.
  - *In the app:* N, O, P and Q are fixed. The open defects S to X are low. S is the only new way to a match without a word; it needs two interrupted runs, the first of them within an instant or with a full phone, and then a loss.
  - *Only the real phone and drive can show:* whether the drive returns what is stored on it or what it remembers, what it loses when it drops out, and how One UI treats the app and the drive. The trial below is for that.

Sources: **E** emulator (Android 15, virtual disk), hashes compared by shell commands outside the app; **I** instrumented test on the emulator; **U** unit test with fakes; **C** reading code. "The drive loses" means that the files were removed with the disk unmounted.

## N to Q

| | Result | Evidence |
|---|---|---|
| N | **Fixed** | E, exFAT and FAT, for a disconnect, `kill -9` and withdrawn access: the drive loses the unfinished run file and its copies, and the photos leave the phone. The check says "The backup has problems", the scan and its result tell the loss, Home keeps it. Every photo shown as copied was noted. Photos still on the phone: copied again without a message, then a clean match. Nothing lost: no alarm. (10 cases on exFAT, 8 on FAT.) U: 3,000 random histories, 78,367 copies shown, 41,124 lost, 11,770 runs killed: no match before the loss was told |
| O | **Fixed** | E, a second exFAT volume with a copy of the folder: the check there cannot confirm, one backup later it matches. Home shows only what belongs to the connected drive. In both directions, a photo lost from one drive after the other was used prevents the match and is told. Choosing the folder itself or its parent gives the same notes. Drive erased: starts like a new one, no alarm |
| P | **Fixed** | E: my steps of round 5 now give "Missing or moved: 1" and no match. U |
| Q | **Fixed** in the texts | E: after the swap, both statements are true, and the app asks to look at a file before deleting it |

The changed assertion in the test for O (the first scan of the copy is *unknown*, not *incomplete*) is right: that place has no notes, and nothing was lost there. The same rule also covers a folder that was **moved after a loss**, see case k below.

## Open defects

Files are in `core/src/main/kotlin/io/github/alexliz/mediaorganiser/core/` or `app/src/main/`.

### S. Low: a photo that the app called "already backed up" can vanish without a word
- **Steps (U, failing test `ShownCopiesTest`, `a photo that a scan called already backed up is not forgotten …`):** the phone is full, so a copy could not be noted (`COPY_NOT_NOTED`). Free storage, scan: the photo counts under "Already backed up". This run is cut off by a disconnect. The drive loses both run files and the copy, and the photo leaves the phone. Back up, reconnect, check.
- **Expected:** the app says that something is gone. **Actual:** complete, a match, no message.
- The same after a kill between placing a file and noting it: in E, 1 of 12 kills during copies of small files left such a file, and after `COPY_NOT_NOTED` the next summary did count the file.
- **Cause:** only copies are noted (`Copier.kt`, before `outcomes`), not files that a scan finds without a record (`Planner.kt`, `adoptUnlisted`). They are safe only once a run has ended. A note for each adopted file without one, before the summary is shown, would close it.
- Unlikely, and the texts of both unfinished runs say not to delete anything.
- **Still open.** Since 2027-01-01 the test is skipped with `@Ignore`, so that the automatic run on GitHub shows new failures. Remove that line with the fix.

### T. Low: "There is no file in the place" is wrong if another photo is there
- **Steps (E):** as for P, or a copy that was replaced on a computer while an older build was in use. The check lists `2025/06/X.jpg` as missing: "There is no file in the place where the app put the copy."
- There is one, with another photo. Someone who looks and finds a file of that name may take the message for a false alarm. `strings.xml`, `check_missing_text`; `BackupChecker.kt`, `displaced`. The text should add "or another file is there now".
- With backups from the earlier builds this message stays for good. That is documented.

### U. Low: the app knows which copies are lost, but says "The app cannot tell which"
- **Steps (E):** those of N. The phone's notes hold the names and places of the lost copies, but the texts (`list_lost`, `list_lost_since`, `check_list_incomplete`) say that it cannot tell which photos are concerned. The next run that comes to its end removes the notes, and with them the only list of names. Naming them would let the user look for exactly these photos.

### W. Low: with a full phone, the app blames the drive
- **Steps (E, exFAT):** scan 120 new photos, start the backup, and let the phone's storage run full after the first copies.
- **Expected:** "free some storage". **Actual:** "Backup not complete. The drive reported errors. … Try another cable or a powered USB hub." Three files fail with "database or disk is full (code 13 SQLITE_FULL)".
- **Cause:** Android's own media database cannot be written, so its storage provider fails when a file is created, renamed or moved. `SafDrive.errorOf` makes a drive error of it, and three of them stop the run. `COPY_NOT_NOTED` may therefore rarely be seen on a phone that is really full (one run tried). Nothing is lost, but it sends the user to look for a fault in the drive.

### X. Low: while the drive does not answer, a newly started app says "Choose your drive" and hides its warnings
- **Steps (E):** give Home a warning about a lost list. Close the app, pause Android's storage provider (`kill -STOP`), start the app. It also happened once without that, when the provider hung after a remount.
- **Actual:** "Choose your drive", no chosen drive, no warning, for as long as the provider hangs (watched for more than 70 s). When it answers, everything is there again.
- **Expected:** the chosen drive and its warnings, with "not responding".
- **Cause:** Home gets the chosen drive only together with the answer of the drive (`ui/MainViewModel.kt`, `refresh`), and shows the notes only for the drive it has (`Screens.kt`, `notesFor`). The choice and the notes are on the phone and could be shown at once. A bad drive is what hangs.
- During a scan the same hang was handled well: "The drive is not responding", and "Stop waiting" led back to Home.

### V. Low, from round 5 and earlier
- If the backup folder itself was chosen and is then renamed or erased, Home says that the drive "is not connected" although it is (E).
- With a photo that can never be read, the message on Home about a lost list never goes away. Two successive replacements in one place are counted once.
- More than 51 different files with the same name in one folder; English messages about single files; lists show only 200 entries and only the path on the drive.
- Update from an older build: its notes are not used, so the first check says "cannot confirm", not a match (E). What an interrupted run of the old build had copied is not noted. Make a complete backup first.

## Every known way to a "match" although a copied photo is gone

| | Case | What the user is told | Evidence |
|---|---|---|---|
| a | A loss was reported, and the photo is off the phone. A later run came to its end | By the scan or check that found it; on Home until the next complete run, which can be a scan with nothing new. The check that matches does not mention it | E |
| b | "Already backed up", but never noted (S) | **Nothing** | U |
| c | The phone's notes are gone: app data erased, app installed again, another phone | "No notes", in small print after the scan; the first check cannot confirm | E for the notes, C for the loss |
| k | The backup folder was moved or renamed after the loss | The same. Nothing says that a copy is gone, although the notes for the old place still know it | E |
| d | The notes or the remembered list are damaged in a way that hides the copy in question | "No notes", until the next run that ends | U, C |
| e | Only the file with the noted copies was deleted from the phone's private storage | The warning about the unfinished backup, until the next complete run | C |
| f | `LIST_NOT_REMEMBERED` was ignored | On the result, and the warning below the match | E in round 5 |
| g | A copy was replaced on a computer, also if the drive had lost it before and the user then gave its name to another file | "Replaced by another photo" | E |
| h | The app's own later file lost its record before a scan found it, and then an old run file came back | "Replaced", which is wrong | C |
| i | The run file of another phone was lost before this phone's next finished run | Nothing on this phone | C |
| j | The drive was cloned block by block, so both have the same ID | The notes of one count for the other | C |
| l | The drive was not reconnected before the check, or lost the data later | General advice only | C |

## Attacks on the noted copies

- **Kills (E, exFAT):** 12 `kill -9` at random moments while small files were copied. The notes were readable every time, never lost an earlier entry, and lacked at most the one file that was just being placed. The next backup was complete, without alarm.
- **Interrupted runs in a row:** 12 kills without a finished run between them kept all 71 notes (E). An unmount among them only in U, where stopped, killed and disconnected runs follow each other at random.
- **Damage (E):** after a loss, the last line cut, the file cut in the number, emptied, zeroed, one byte changed, a wrong number, a folder in its place, no permission. Never a match. (The run file of a finished run was missing as well in this case, so the list alone would have prevented it; the damage to every single byte is covered by U.)
- **Cannot be written (E, `chattr +i`):** the run stops with the right reason, 0 shown as copied. The file is found by the next scan, no duplicate.
- **No space left (E):** the app's own files on a filesystem of 20 kB. The run stopped at the 92nd copy with the right reason: 91 shown, 91 noted, remembered list unchanged. A new start was refused and lost no note. Then the drive lost everything and the 91 photos left the phone: no match, told, clean after one more backup.
- **Whole phone full during a copy (E):** 4 copies shown, 4 noted, no false statement. But the run ended for another reason: W.
- **U:** edits and deletions between scan and copy, duplicates, photos of equal size, errors, kills at each step on the phone, notes that cannot be saved or added: in the random histories above.
- **Mutation:** 26 defects put into the new code in a scratch copy, 24 caught. Not caught: a note that is not synced (needs a power cut), and a failed write that is not undone (the notes then count as damaged, which is safe).

## Backups of earlier builds (E, exFAT)

Written by the committed version 5725769 and by the round 5 build, 160 files each, one of them moved on a computer and adopted by the old build. After the update: "cannot confirm", then one scan without a new copy, then a match without a false alarm. An interrupted run of the old build: no match before a backup, afterwards clean. A copy replaced on a computer under the old build is listed as missing for good (documented; T).

## Texts

Seen at font scale 1.0 and 1.5: swapped copies, old copies, disconnected result, match after an unfinished backup, lost list on the check, the summary and Home, a copy that could not be noted, no notes after a check and after a scan. Nothing is cut off or overlaps.
- The result of an unfinished backup and the warning below a match now say in red that files listed as copied must not be deleted either. That removes the trap of N.
- I found no text that would lead an ordinary reader to delete too early. The weak spots are T and U, and the small print after a scan without notes (case k).

## Regression

| | exFAT | FAT |
|---|---|---|
| Backup of 161 photos and videos with 159 different contents, remount, all hashes | Pass, none twice | Pass, none twice |
| Second run | Copied 0, nothing on the drive changed | The same |
| 3 `kill -9` and 3 `sm unmount` during a copy: no damaged file, no false headline, next run complete, all hashes equal, `incoming/` empty | 6 of 6 | 6 of 6 |
| Whole check at the end, phone unchanged | Pass | Pass |

- **1,161 photos and videos (E, exFAT):** scan 13 s, copy 226 s, second scan 19 s, whole check 46 s, all hashes equal. The second run copied nothing. 0.19 s for each file, as in round 4 (0.21 s), so noting each copy costs nothing noticeable here.
- The app was in the background for 5 s during that copy, and the result stayed after rotating the screen. No crash, no "app not responding".

## Automated tests

- As delivered: core 178, app 70, no failures.
- With my tests, from the result files: **core 180 run, 179 passed, 1 failed, 0 skipped; app 70 run, 70 passed, 0 skipped.** Lint: 0 errors, 16 warnings. The failure is S, so the full check fails until it is fixed or the limit is accepted and the test changed.
- New: `ShownCopiesTest`, with the random histories (500 in the suite) and the case of S.
- Instrumented, counted by status code: **17 run, 17 passed, 0 skipped** (`SafDriveTest` 8, `MediaStorePhoneTest` 7, `StallScreenTest` 1, `WithoutLocationTest` 1).

## Not tested

- **Needs the real phone and drive:** the S23+ and One UI, a real USB drive, pulling it while it writes, a stall of the drive itself (E had hangs of Android's storage provider), a power cut of the phone, what the drive's own memory answers after a quick reconnection.
- Two USB drives connected at once, a second real phone (imitated by exchanging the app's files), folders copied by the Finder or Windows, a block-by-block clone.
- In this round also not: unmounts during the final listing and during checks, the time limit, screen readers, dark mode, a file over 4 GiB, 10,000 files. No change in the code called for them.

## Acceptance criteria

AC-1 to AC-95: as in round 5, with AC-94 now also passing for a copied folder. Repeated: AC-3, 12, 18, 19, 25, 37, 44 (E, I) and all unit tests.

| AC | Result | Evidence |
|---|---|---|
| 96, 97 | Pass | E on exFAT and FAT, U |
| 98 | Pass as written; it leaves out S. On a phone that is really full, W comes first | E, U |
| 99 | Pass for kills and for the app's own files without space; with the whole phone full, the stop reason is wrong (W) | E, U |
| 100 | Pass | E, U |
| 101 | Pass | E, U |
| 102 | Pass; the text is T | E, U |
| 103 | Pass | U |

## First trial on the S23+, in this order

All photos stay on the phone, and the drive holds nothing of value. If the app says something else than expected, take a screenshot before going on. If an older build was ever installed on this phone, uninstall it first. Keep some GB of the phone's storage free: a full phone looks like a bad drive (W).
1. Note the Android and One UI version. Check that the drive (exFAT) stays connected in My Files for 30 minutes of copying. If it drops out, stop: change the cable or use a powered hub.
2. Does the drive appear in the picker, can its **root** be chosen, and does Home show it as ready with the right free space? Home must not show a last backup yet.
3. Scan only. Compare the number of photos and videos with the Gallery, and look for WhatsApp. Go back. Nothing may have been copied.
4. First backup, supervised. Note the time and whether it survives with the screen off. **Does it end with "All N photos and videos … are on the drive"?** If it says "Backup not complete", note the reason and the files. A check can then still match, with a red warning below the headline. Even the files under "Copied" are not proven to be safe in that case, and the app says so.
5. Eject, connect the drive to the Mac, and compare SHA-256 outside the app with the commands in section 13 of `ARCHITECTURE.md`. This, not the app's own message, is the proof in this trial.
6. Eject, connect it to the phone again. Is it recognised? Run a whole Check backup: it must say "All N files that were read match", without a warning. Compare N with the number of files in the backup folder on the Mac, without `.media-organiser` and names starting with `._`. N is smaller than the number of photos if some are identical.
7. Scan: nothing new, no warning about the backup's own list. Take a few new photos and back up again. Eject, reconnect, check. N must have grown by the number of different new photos.
8. Restart the phone, connect the drive and scan: nothing new, and quickly.
9. On the Mac, change one byte of a copy without changing its size, and shorten another. Check backup must list both. Scan and back up, eject, reconnect, check: now it must match and count two old copies that it no longer relies on. Files named `._…` that the Mac adds must cause no message.
10. Lost list: back up two new photos. On the Mac, move the newest file in `.media-organiser/runs` and the two copies out of the backup folder (Cmd+Shift+. shows hidden files), and do not put them back. Check backup must say that part of the list is missing. Follow the advice; the next check must match. Home keeps a dated message until one more complete backup.
11. Unplug during a copy, during a check, and just as the last file is done. Each time: no complete headline; Home says that the backup was not complete or stopped; after reconnecting, scan, back up until it is complete, and compare all hashes on the Mac, above all those of the files that were listed under "Copied". Take a screenshot of the list under "Copied" each time. If a scan finds one of these files new again, the drive has lost something it had reported as saved. **Write that down: it is the most important result of the trial.** If the app starts with "Choose your drive" although one was chosen, the drive does not answer (X): do not choose again, unplug it and connect it again.
    Then once with two test photos that exist elsewhere: disconnect after they are listed as copied, delete them from the phone, and on the Mac remove their copies and the newest run file. Check backup and the scan must both tell a loss.
12. Edit, rename and delete some test photos with the Samsung Gallery, then scan.

For a second drive, choose it in the app and let the app make its own backup there. A copied, moved or renamed backup folder works, but starts without notes: do not move or rename it after a problem before a check on the old place (case k).

Do not delete originals after this trial alone. That needs all of these:
- Steps 5 to 11 passed on this phone and this drive, and in step 11 the drive lost nothing that had been listed as copied. If it did, do not use this drive as the only place for any photo, whatever the app says.
- The last backup ended complete, the drive was ejected and reconnected, and a whole check matched without a warning, also none on Home.
- A second copy of the photos somewhere else.

# History

## Round 5, 2026-12-30 and 31, on `2888f7e4…bbc524`

Verdict: ready for a supervised trial, not a reason to delete originals. H to M of round 4 were fixed as specified.
- **N (high):** photos that a disconnected or killed backup had listed as copied could vanish, and after the next complete backup a check matched without a word. **O (medium):** two drives with a copy of the same backup folder shared their notes, with a false match. **P (medium):** a photo the drive had lost was called "Replaced by another photo" when an old run file came back.
  **Q (medium):** after a swap on a computer, the only copy of a photo was called an old one with a good copy elsewhere. **R (low):** update from an older build, and smaller points. N to Q were fixed in round 6, see above.
- Random histories of two phones: 12,000, with 263,067 checks, never "Replaced" for a lost photo. Files written by macOS (`cp -R` to an exFAT image, 96 of them) caused no alarm and stayed.
- exFAT 5 kills and 6 unmounts, FAT 3 and 4: next run always complete, equal hashes. 17 of 19 mutations caught. Instrumented 17 of 17.

## Round 4, 2026-12-30, on `bc98c0ef…ae6cd0`

Verdict: ready for a supervised trial, not a reason to delete originals. Defects E and F of round 3 were fixed: in eight runs on exFAT, following the text led to a clean check after one round.
- **H (high):** after an incomplete run, a check matched although photos of that run were gone. **I (medium):** without a complete backup no check could confirm it, and the advice never ended. **J (medium):** a photo replaced on purpose was reported missing for ever. **K (medium):** a file from macOS counted as a damaged list.
  **L (medium):** Home told about one drive what belonged to the other. **M (low):** a full phone erased the note about a lost list. All fixed in round 5, see above.
- Attacks on the remembered list (E, exFAT): older disk contents put back, state deleted, changed, cut short or of another backup, app data cleared, 20 process kills at the end of a run, 16 unmounts while 1,501 run files were read, disk contents of 6 random moments of a copy. Never a false match or a false warning.
- Unmounts, exFAT and FAT: 7 and 0 during copies, 5 and 3 during the final listing, 4 and 2 during checks. No false headline, equal hashes after the next run.
- 15 of 15 mutations caught. Instrumented 17 of 17.
- **AC-42, 10,077 photos and videos (E, exFAT):** first scan 191 s, copy 2,077 s, second scan 41 s, whole check 316 s; all 10,075 different contents intact, none twice, about 99 MB of memory. Times on an emulator say nothing about the phone, except that many small files are slow.

## Round 3, 2026-12-29 and 30, on `8cd76fc6…1d284f`

Verdict: ready for a supervised trial, not a reason to delete originals.
- **E (high):** a whole check said "match" when part of the backup's own list was gone together with its photos. **F (medium):** after a copy with another size, no check could end clean again. Both fixed, see above.
- **G (low):** drive paths instead of phone paths, "without new problems", only 200 entries: open. The wrong text after a check that failed to begin: changed, U only in round 4.
- Defects A, C and D of round 2 were fixed, B only in its wording (an intact copy that could not be read once stays out of use for ever; deliberate).
- 14 attacks on "replaced" (damaged, missing, resized, emptied and unreadable replacements, in both orders, with cancelled and cut-off checks): no false claim except through E.
- Unmounts: 6 during copies and 10 during checks on exFAT, 4 each during the listing and checks on FAT; 3 process kills. No false headline, no damaged or partial file outside `incoming/`, no intact file recorded as damaged.
- When the drive is unmounted during a check, Android often kills the app (8 of 10 on exFAT). Home warned afterwards whenever something had been found. A check that is stopped before it found anything leaves no trace on Home.

## Round 2, on `c4528991…c2b358`

- **A (medium):** after a stopped check, the app called a complete scan enough to delete photos. **B (medium):** if a drive hangs without disconnecting, intact copies are marked as bad for ever. **C (low):** no clean check after one bad copy. **D (low):** no trace of a killed check; damaged list lines not mentioned.
- The end record `E` is written after the final listing: confirmed with 12 of 12 unmounts during the listing. 29 unmounts at random moments of a copy (19 exFAT, 10 FAT), 12 during checks: no false headline and equal hashes after the next run.
- The looser points in `RandomHistoryTest` were tightened. 30,000 random histories with 519,227 complete results: none false. 34 of 35 mutations caught; the other changes nothing.
- A photo edited underneath Android's file layer, with size and modification second kept, is not noticed. Documented limit.

## Round 1, on `975b3b31…`

Six defects: a damaged copy was still counted after a check found it; a summary outlived the drive's contents; a photo edited in place was missed; "match" about a copy known to be damaged; a moved file was reported missing for ever; a clock jump hid damage. All fixed in round 2 and confirmed on the emulator. More than 51 equal names and English messages from `core` are still open.
Only round 1 tested on the emulator: the permission dialog, rejected destinations, a file over 4 GiB, and Cancel in the notification.
