# Test report

Round 3, 2026-12-29 and 30, on `app-debug.apk` with SHA-256 `8cd76fc6…1d284f`. Specification: `ARCHITECTURE.md`.
The laptop slept from 29 December, 11:38. Everything recorded before that is used. The FAT part, which was running then, was discarded and done again on 30 December with a new emulator.
Rounds 1 (`975b3b31…`) and 2 (`c4528991…`) are kept as history at the end.

**Verdict**
- **First supervised trial on the S23+: yes**, with an empty or expendable drive, while all photos stay on the phone.
- **Relying on the app to delete originals: no.** The app now makes a whole Check backup the condition for deleting. That check can say that everything matches
  although the newest photos are no longer on the drive (defect E). A scan after reconnecting did notice both cases that were found, so scan first and then check; the app does not say so.

Sources: **E** emulator (Android 15, virtual disk), hashes compared by shell commands outside the app; **I** instrumented test on the emulator; **U** unit test with fakes; **C** reading code or build output.

## Open defects

Line numbers refer to `core/src/main/kotlin/io/github/alexliz/mediaorganiser/core/` or `app/src/main/kotlin/io/github/alexliz/mediaorganiser/`.

### E. High before originals are deleted: a whole check says "match" when part of the backup's own list is gone
- **Steps 1 (E, exFAT):** back up 47 files, then 5 new photos. "All 52 … are on the drive." Eject. Put the disk back to its state before the second backup, which is what a drive
  that lost its last writes looks like. Reconnect and run Check backup, exactly as the result screen says.
- **Expected:** no match, or at least a warning that the last backup is not on this drive.
- **Actual:** "All 45 files that were read match. For everything in the backup's list, this check read a copy that has the content that was copied." Home still says
  "Last backup: …, complete. New files copied: 5." The 5 photos have no copy at all. A user who now deletes them, as the texts allow, loses them.
- **Steps 2 (E; U, failing test):** damage one line of a list file and the photo that it describes. **Actual:** "All 44 files that were read match". The same with the last list file cut to 0 bytes.
- **Cause:** `BackupChecker.kt:54` checks only files that still have a readable `F` record. `BackupIndex.damagedLines` is counted (`BackupIndex.kt:83`), but nothing uses it. Neither the names nor the number
  of the run files is compared with anything the phone remembers. A lost list file and its photos were written at the same time, so they are likely to be lost together.
- Section 14 says of data lost after a run was closed properly: "Check backup finds this." That is only true if the list survived. Rule 3 of section 1 also covers the damaged lines, because the app already has that evidence.
- The numbers do not help the user: 47 photos give "45 files", because equal photos are stored once.
- **What works today (E):** a scan after reconnecting does notice it ("New: 5", and "New: 6" with the damaged one). So: reconnect, scan until nothing is new, then a whole check, without unplugging in between. For these two cases only the scan was seen to notice the loss; the whole sequence was not run through.
- Round 2 listed the damaged lines as low. It is more serious now, because the texts name the check as the last step before deleting.

### F. Medium: after a copy with another size, no check can end clean again, and the advice never ends
- **Steps (E, exFAT; U, failing test):** shorten one copy, as a repair of the file system can do. Check, scan and back up, reconnect, check. Repeat.
- **Expected:** once the new copy was read, the old one is listed as replaced, as with other bad copies (section 9, rule 6: "the next check knows it").
- **Actual:** "The backup has problems … Copies the app does not rely on: 1" in every check (3 rounds of the advice), although the photo has an intact copy that the check read. The scan does not mention the file.
- **Cause:** `BackupChecker.kt:101-107`: another size makes no finding, so the file is never "known". It is reported as new damage each time.
- **Risk:** safe for the headline, but it is what defect C was about: it teaches the user to ignore the warning, and new damage hides behind it. The only way out is to rename or delete the file on a
  computer, and the text offers that only for files that the user changed.

### G. Low
- **Listed files are hard to match with photos on the phone.** The advice says "If a file is listed again, keep its photo on the phone", but the lists show only the path on the drive. `Pictures/B/IMG_0001.JPG` is
  `2023/11/IMG_0001_1.JPG` there (E), and nobody will find that name on the phone. The index knows the original paths. `Screens.kt:490-494`.
- **"without new problems" asks the user to remember the previous list.** The screen does not say which problems are new. `check_advice`, `check_not_whole`.
- **Only the first 200 files of a list are shown.** With 250 problems the screen ends with "…and 50 more" (E). Then "if a file is listed again" cannot be followed for the rest. `Screens.kt:78`, `:425`.
- **After a check fails to begin** because the drive disconnected, the text says "connect the drive and scan again" (C, `problem_drive_gone`).
- **From round 2, still open:** more than 51 different files with the same name in one folder (`Copier.kt:290`); messages about single files are English text from `core`.

### Known limits, not counted as defects
- Intact copies that could not be read once stay out of use for ever (B, a deliberate decision). It caused no false "complete" or "match" in this round.
- A check that is stopped or killed before it found anything leaves no trace on Home (E). Home then still says to run Check backup before deleting.
- Damage without a change of size that no check has read yet is not in the "complete" headline. The texts now say so.

## Defects A to D of round 2

| | Status | Evidence in round 3 |
|---|---|---|
| A | **Fixed** | E: two damaged copies, check cancelled after the first. The advice was followed literally: scan, backup, reconnect, whole check. That check found the second one. Only after the next round did the app say "match", and then every photo had an intact copy |
| B | **Wording fixed**, behaviour kept on purpose | E: all reads failed while the drive stayed mounted; three intact files listed under "Could not be read". The text is true: they "may still be fine". After following the advice, all photos had good copies and the next check was clean |
| C | **Fixed for damaged and unreadable copies**, not for copies with another size (F) | E: see below |
| D | Killed check: **fixed** (E). Hidden folder in the message: **fixed** (E). Damaged list lines: open, now E. Same names and English texts: open | |

**Attacks on "replaced"** (E, exFAT; each compared with the hashes of the phone and the drive). A known bad copy whose replacement was damaged, missing, resized, emptied or unreadable; the good copy first in path order and then damaged,
missing or resized; both copies bad; the photo no longer on the phone; the good copy moved without a scan; the bad copy deleted; the check cancelled 5 times (2 before and 3 after the good copy was read); and the drive unmounted 4 times on the way to the good copy, where Android killed the app each time and nothing was claimed.
A bad copy was called replaced only if the check had read a good one. No photo without a good copy was under "match", except through defect E.

## What was run

| | exFAT | FAT |
|---|---|---|
| Backup, remount, whole check, second scan, hashes | Pass (30 December) | Backup, remount, hashes and second scan pass, 647 files in 663 folders (30 December). The result of an undisturbed whole check was not recorded |
| Unmounts during a copy | 6 | 0 |
| Unmounts during a check | 6 with two damaged files each, and 4 with a known bad copy | 4 with two damaged files each (30 December) |
| Unmounts during the final listing | 0 (12 in round 2) | 4 of 4 hit it (30 December) |
| App killed with `kill -9` during a check | 3 | 0 |
| False complete headline, unfinished file outside `incoming/`, intact file recorded as damaged | 0 | 0 |

- After every interruption, the next run ended complete, with equal hashes. Checks changed nothing on the drive. No crash; no file on the drive left open.
- When the drive is unmounted during a check, Android often kills the app (8 of 10 times on exFAT, 0 of 4 on FAT). Home warned afterwards whenever something had been found.
- Screens looked at for cut-off text, all complete: stopped check, check with problems, "Could not be read", unreadable list file, match with and without replaced copies, Home with the warning. Only with the default font size, in portrait and in English.

**Only in unit tests:** time limit, abandoned check and "result could not be saved" with their texts; the message about a damaged ID file; every storage call as the point of failure.

**Not tested in round 3:** a real USB drive, the S23+ and One UI; a real stall; a sudden removal of the disk (only `sm unmount`); AC-42; rotation (round 2); large font sizes and screen readers; a file over 4 GiB (round 1).

## Automated tests

- As delivered, reported by the builder and not repeated: core 119, app 36, 0 failed, 0 skipped.
- With the tests added in round 3, final state, counted from the result files on 30 December: **core 121 run, 119 passed, 2 failed, 0 skipped; app 36 passed.** The two failures are defects E and F, in `BackupCheckerTest`:
  `a check does not end with a match if it cannot read a line of the backup's own list` and `a copy with another size is no problem any more once its photo was copied again`. So `:core:test` fails until they are fixed.
- `RandomHistoryTest` is stricter: for every copy called replaced, the fake drive must have seen a good copy with the same content being read to the end. It held for all 627.
- Mutation: 6 defects put into the checker in a scratch copy, all caught, 4 of them also by the random histories.
- Instrumented, counted by status code: **17 run, 17 passed, 0 skipped** (`SafDriveTest` 8, `MediaStorePhoneTest` 7, `StallScreenTest` 1, `WithoutLocationTest` 1 after its permission was revoked).

## Acceptance criteria

Evidence is from round 2, unless "round 1" or "R3" (round 3) is stated. Rounds 1 and 2 tested earlier builds.

| AC | Result | Evidence |
|---|---|---|
| 1, 2, 3 | Pass | U; E folders of the test media |
| 4 | Pass | U |
| 5 | Pass | U; E suffixes for equal names |
| 6 | Pass | I `MediaStorePhoneTest` (R3); E |
| 7 | Pass | I `WithoutLocationTest`, really run (R3); U |
| 8 | Pass | U. The system dialog: E in round 1 only |
| 9, 10 | Pass | I (R3); E |
| 11 | Pass | U; I missing primary volume |
| 12 | Pass | E hashes, sizes and times unchanged after backups and checks; sizes and times after the disconnect runs. Not compared separately after Cancel |
| 13 | Pass | U; E "Is this your drive?" with Yes. Rejections: E in round 1 |
| 14 | Pass | U. E in round 1 |
| 15 | Pass | E ID changed and removed; U |
| 16 | Pass | E FAT; U |
| 17 | Pass | E both figures shown; U |
| 18 | Pass | E all hashes, exFAT and FAT (R3) |
| 19 | Pass | U every call; histories; E disconnects and kills |
| 20 | Pass | U; E damaged files untouched; C |
| 21, 22 | Pass | U only |
| 23 | Pass | U. E with a real file over 4 GiB in round 1 only |
| 24 | Pass | E; U |
| 25 | Pass | E (R3) |
| 26 | Pass | E Cancel in the app; U. Cancel in the notification: E in round 1; round 2 tapped too late |
| 27 | Pass | U; E a second run copied nothing |
| 28 | Pass | E, defect 3 fixed; U. Limit above |
| 29 | Pass | E; U |
| 30 | Pass | E run file deleted; U every line |
| 31 | Pass | E; U |
| 32, 33 | Pass | U only |
| 34 | Pass | E; U |
| 35 | Pass | U every condition; histories. See defect A for what the headline cannot know |
| 36 | Pass | E rotation, Home and screen off during a copy; rotation at the summary |
| 37 | Pass | E 4 kills; U |
| 38 | Pass | E timeout set to 3 s |
| 39 | Pass | C `aapt2` on this APK |
| 40 | Pass | E, I no open file after runs, cancel and checks |
| 41 | Pass | E; U (R3). Only for files that are still in the list: see defect E |
| 42 | **Not verified** | Not repeated in any test round; the builder reports a pass |
| 43 | Pass | U every call; E (R3) |
| 44 | Pass | E; U |
| 45 | Pass | E index cut and ending in garbage; U |
| 46 | Pass | E 6 times; I; U |
| 47 | Pass, fake drive | I in real time (R3); U. No real stall was produced |
| 48 | Pass | U; E third read error stops a check |
| 49 | Pass | E, U (R3) |
| 50 | Pass | E unreadable copies were copied again (R3); U |
| 51 | Pass | U every call; E checks cut off by unmounting and cancelling (R3) |
| 52 | Pass | E all files on the drive compared (R3); U |
| 53 | Pass | U only |
| 54 | Pass | U with a second phone; E the `D` record is on the drive |
| 55 | Pass | E; U |
| 56, 57, 58 | Pass | U only |
| 59 | Pass | E; U |
| 60 | Pass | U only |
| 61 | Pass | E disconnects during the listing, exFAT in round 2, FAT in R3; U |
| 62 | Pass | E; I; U |
| 63 | Pass | U only |
| 64 | Pass | E; U |
| 65, 66 | Pass | U only |
| 67 | Pass | E both texts (R3); U |
| 68 | Pass | U, oracle made stricter |
| 69 | Pass | E cancelled, disconnected, drive errors; U. Time limit, abandoned and "could not be saved": U only |
| 70 | Pass | E; U. But the advice has no end for a copy with another size: defect F |
| 71 | Pass | E good copy after and before the bad one; U, random histories. Not for a bad copy with another size: defect F |
| 72 | Pass | E damaged, missing, resized, emptied, unreadable; U |
| 73 | Pass | E; U |
| 74 | Pass | E cancelled before and after the good copy was read; U every call |
| 75 | Pass | E app killed after a missing and after a resized file; U |
| 76 | Pass | C all texts; E |
| 77 | Pass | E unreadable list file. The text about a damaged ID file: U only |

## First trial on the S23+, in this order

All photos stay on the phone, and the drive holds nothing of value. If the app says something else than expected, take a screenshot before going on.
1. Note the Android and One UI version. Check that the drive (exFAT) stays connected in My Files for 30 minutes of copying. If it drops out, stop: change the cable or use a powered hub.
2. Does the drive appear in the picker, can its **root** be chosen, and does Home show it as ready with the right free space?
3. Scan only. Compare the number of photos and videos with the Gallery, and look for WhatsApp. Go back. Nothing may have been copied.
4. First backup, supervised. Note the time and whether it survives with the screen off.
5. Eject, connect the drive to the Mac, and compare SHA-256 outside the app with the commands in section 13. This, not the app's own message, is the proof in this trial.
6. Connect it to the phone again. Is it recognised? **First scan**: it must find nothing new. **Then run a whole Check backup**, without unplugging in between. Compare its N with the number of files in the backup folder on the Mac, without `.media-organiser`.
7. Take a few new photos and back up again. Eject, reconnect, scan, check. N must have grown by the number of different new photos. If not, that is defect E on the real drive.
8. Restart the phone, connect the drive and scan: nothing new, and quickly.
9. On the Mac, change one byte of a copy without changing its size, and shorten another. Check backup must list both; scan and back up; reconnect, scan, check. The first must now count as replaced. The second stays listed (defect F).
10. Unplug during a copy, during a check, and just as the last file is done. Each time: no complete headline; after reconnecting, scan, back up and compare all hashes on the Mac. Look for intact files under "Could not be read".
11. Edit, rename and delete some test photos with the Samsung Gallery, then scan.

Do not delete originals after this trial. That needs at least: defect E fixed and tested again, step 5 passed on this drive, a scan and a whole check after reconnecting that find nothing, and a second backup somewhere else.

# History

## Round 2, on `c4528991…c2b358`

Its verdict was the same: ready for a supervised trial, not a reason to delete originals. The current status of A to D is above.

### Open defects

Line numbers refer to `core/src/main/kotlin/io/github/alexliz/mediaorganiser/core/` or `app/src/main/kotlin/io/github/alexliz/mediaorganiser/`.

#### A. Medium: after a check that did not finish, the app says a complete scan is enough to delete photos
- **Steps (E, exFAT):** back up 47 files. Damage two copies without changing their size. Remount. Check backup, and cancel after the
  first damaged file was found. Scan, then Start backup.
- **Expected:** the user is told that the rest of the backup was not checked, and to run a whole check before relying on it.
- **Actual:** the check says "The check did not finish … Files checked: 2 … Do not delete photos from the phone before a new scan ends
  with the message that all of them are on the drive." The new scan ends with "All 47 photos and videos … are on the drive." One
  original (`20241215_120011.jpg`) had no intact copy. The app had never read that copy.
- **Cause:** `ui/Screens.kt:484` shows `check_advice` for every check with problems, also a stopped one. A normal scan cannot see such
  damage (section 14, first point). That limit is accepted; the advice is wrong about it. It also applies after a whole check: the files that
  are then copied again have only been read back at once, possibly from memory.
- A check stops early exactly when a drive is bad: at a disconnect, or at the third unreadable file.

#### B. Medium: a drive that hangs without disconnecting gets intact copies marked as damaged for ever
- **Steps (E, exFAT on device-mapper):** intact backup. Start Check backup and let every read fail, while Android keeps the volume mounted.
- **Expected:** the check ends with a drive error. No intact copy is recorded as bad.
- **Actual:** the check ends with "The drive reported errors", as it should, but three intact files are now in `findings.tsv`. The next scan
  copies them again. Every later check of the healthy drive says "The backup has problems … Damaged: 3".
- **Cause:** `BackupChecker.kt:96-101` and `Planner.kt:244-253` store each read error at once. The 3-second wait (`SafDrive.kt:82`) only helps if
  Android notices the removal in that time. `isPresent()` reads the small ID file, which Android can answer from memory. Each further attempt can mark up to three more.
- **Risk:** safe for the headline, and costs extra copies. But if the original has left the phone, an intact only copy is called damaged and
  nothing in the app can undo that. Renaming it on a computer turns "damaged" into "missing" for ever (C).
- With the ID file not in memory (5 attempts) the app correctly said the drive had disconnected and stored nothing.

#### C. Low: a check cannot end well again after one bad copy, and hides new damage among old
`BackupChecker.kt:81` lists known bad copies in every check, also when a good copy with the same content exists. After several rounds the list held 29 files,
old and new mixed. The user can never see "All N files match" again without deleting or renaming those files on a computer, and the text does not say that
deleting a replaced copy is safe. This follows AC-49, but it teaches the user to ignore the warning. Listing "new" and "already replaced" apart would solve it.

#### D. Low
- **A check that is killed after finding only missing files, or files with another size, leaves no trace.** Only findings are stored, so Home still says "complete"
  (E: two files deleted, app killed during the check). The next scan notices such files. `BackupChecker.kt:70`, `:86`.
- **The message about an unreadable index file** says to delete `.media-organiser/runs/…` on a computer. That folder is hidden in the Finder; the message does not say so.
- **An index with damaged or deleted lines is not mentioned by a check.** "All N files match" covers only files in the list, as its text says. Compare N with the number of files.
- **More than 51 photos with the same name in one folder** (round 1, defect 6): still open and documented. Because names in the index are never used again, each deleted
  and recopied file also uses up a suffix. The message does not suggest a finer folder mode. `Copier.kt:290`.
- **Messages about single files are English text from core.** Now a documented limit.

#### Known limits that were seen again
- A photo edited with both its size and modification second kept, behind MediaStore's back, is not noticed (E, by writing below Android's file layer; same in round 1).
  Edits through the normal path kept a new time and were noticed.

### The change made after the builder's last device run

The end record `E` is now written after the final listing.
- **Correct on the device.** With 666 folders the listing takes seconds. 12 of 12 unmounts hit it. Each gave "The drive disconnected. Backup not complete: 1 of 1 files copied",
  a run without `E`, and a repaired, hash-checked backup after the next scan.
- **The edited tests are not weaker.** The AC-61 test in `EvidenceTest` fails if `E` is written before the listing (with 7 other tests), and the one in `RunControllerTest` still checks that nothing is
  written after giving up. They left one gap: a failure while writing `E` could have been ignored without any test failing. The code is right; a new test now covers write, sync and close.
- A remaining window of milliseconds: if the drive goes after `E` is stored but before its sync returns, the result is incomplete, but the next scan trusts that run.

### The builder's deviations

| Deviation | Judgement |
|---|---|
| Wait 3 s before a finding is stored | Useful and safe. Not sufficient for a drive that hangs (defect B). Costs 3 s for each damaged file |
| Index paths are never used again (`_1`) | Safe, and needed: without it the history tests find an old record that vouches for a new file. Uses up suffixes (D) |
| An unreadable index file stops scan and check | Safe. E with a bad sector: both name the file and say what to do. Deleting it as advised gave a complete, hash-checked backup. Without a computer the user is stuck; that folder is hidden on a Mac |
| A failed lookup during a check counts as unreadable | Safe, but it hardly happens on a real drive: `SafDrive.find` (`SafDrive.kt:127`) turns every failure into "not found" while the folder can be reached, so such a file is listed as missing and no finding is stored |

### The loosened points in `RandomHistoryTest`

- **Exemption for damage nobody has read.** It took the app's own list of findings as proof that nothing was read, and it covered 837 of 6,906 complete results. It could hide a real defect: with the re-reading of
  suspect files removed, the history test still passed (dedicated AC-45 tests did fail). It now uses what the fake drive saw being read, and does not excuse files the scan had to re-read. The same 837 results remain excused, so it had hidden nothing.
- **`BackupException` only after a fault.** Accepted, but the test only asked whether a fault was planned. It now asks whether it happened. Still passes.
- **New `TwoPhonesHistoryTest`:** two phones with different clocks, and changes between the scan and Start.
- **Seeds:** 15,000 histories of each kind in a scratch copy gave 519,227 complete results, none false.
- **Mutation:** 35 reintroduced defects in a scratch copy. 34 are caught. The other (trying to write `E` to a drive that is gone) changes nothing. Two were caught only after new tests were added.

### Disconnects

| | exFAT | FAT |
|---|---|---|
| Unmounts at random moments of a copy (one after it had finished) | 19 | 10 |
| Unmounts during the final listing | 12 | 0 |
| Unmount with immediate mount during a copy | 6 | 0 |
| Unmounts during a check (4 of them after it had finished) | 12 | 0 |
| App killed by Android | 4, all in checks | 0 |
| Damaged or partial file outside `incoming/` | 0 | 0 |
| False complete headline | 0 | 0 |
| Intact file recorded as damaged | 0 | 0 |

Every interrupted copy was followed by a run that ended complete with equal hashes. Checks changed nothing on the drive. Defect B needs a drive that fails without being unmounted.
Also: 4 process kills during a copy, and all reads failing during a copy without an unmount (stopped, disconnected headline; files on the drive were not compared before the next step).

### Automated tests

- As delivered, clean build: core 110, app 31; 0 failed, 0 skipped. Lint: 0 errors, 16 warnings.
- With the tests added in round 2: **core 113, app 31; 0 failed, 0 skipped.**
- Instrumented, counted by status code: **17 run, 17 passed, 0 skipped** (`SafDriveTest` 8, `MediaStorePhoneTest` 7, `StallScreenTest` 1, `WithoutLocationTest` 1, after its permission was revoked).
- Changed in `core/src/test`: new `TwoPhonesHistoryTest`; one new test each in `EvidenceTest` and `FindingsTest`; stricter `RandomHistoryTest`; `World.index()` reads a run file cut
  off before its last line break as the app does; `FakeDrive.readToEnd`.

## Round 1 defects, with their status in round 2

| # | Defect | Status in round 2 |
|---|---|---|
| 1 | After a check found damage, the next scan still counted the copy | **Fixed.** E: both originals copied again, also after an app restart and after a check that was cancelled, unmounted or killed after its finding |
| 2 | A summary outlived the drive's contents | **Fixed.** E: with the app frozen, two photos and a video were deleted; result "Backup not complete. The backup on the drive changed after the scan." The next scan repaired it |
| 3 | A photo edited in place was missed while MediaStore was out of date | **Fixed.** E: copied although MediaStore still had the old size |
| 4 | "All files match" about a copy reported as damaged | **Fixed.** E: every later check lists it; the damaged file is untouched |
| 5 | A moved file was reported missing for ever | **Fixed** if the photo is on the phone or another good copy is known. E |
| 6 | Clock jump hides damage; "Files already copied are safe" | **Fixed.** U, E (new text) |
| 6 | 51 equal names; English messages from core | Open, see D |

