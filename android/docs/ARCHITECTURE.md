# Media Organiser for Android: architecture

Status: version 1 is implemented in `core` and `app` (build steps 1 to 10) and was tested; see `TEST_REPORT.md`. This revision adds the design that fixes the defects found there. **Build steps 11 to 16 and AC-49 to AC-68 are not implemented yet**; everything they rely on is marked **[fix]** where it is specified.

**Purpose, in the user's words:** "I want to have this app in my phone and creates backups of my photos and videos connecting an external hard drive into the phone using usb cable."

Target: the user's own Samsung Galaxy S23+, sideloaded. The phone's Android/One UI version is **not known yet**.

Expected drive: a 6 TB WD My Passport hard disk, GPT, one **exFAT** partition. On the Mac it disconnected by itself soon after being detected, cause unknown. So exFAT is the primary format, and **disconnects and stalls during a run are normal conditions**, not edge cases. The drive may be replaced: nothing in the code may depend on this model, size or format.

How facts are marked: **[doc]** official documentation, **[src]** AOSP source (Android 15 unless stated), **[emu]** observed on the Android 15 emulator, **[?]** not verified. One UI is closed source, so AOSP facts are expectations on the S23+, not guarantees.

## 1. Scope

Connect drive → choose it once → scan → summary → **Start backup** → progress → result → eject.

**Rules that override everything else**
1. Never move, change or delete anything on the phone. The app has no code path that writes to phone media.
2. Never overwrite a file on the drive. Never delete one, except the app's own files in `.media-organiser/incoming/`.
3. Never report a backup as complete if anything was skipped, unreadable or failed, or if the app has, or could cheaply get, evidence that a copy it counts on is gone or damaged.

| Python behaviour | Version 1 |
|---|---|
| Scan for media | Changed: all photos and videos Android lists on the phone |
| Date from EXIF, filename, modification time | Kept, with fixes (section 7) |
| Folders by year / year-month / year-month-day | Kept. Default year-month. Mode "none" dropped |
| `_1`, `_2` on name conflicts | Kept |
| SHA-256 duplicates | Changed: identical content is stored once. Nothing is deleted |
| Moving files | Replaced by copying |
| Dry run | Becomes the summary shown before every backup that copies files |

**Out of scope:** organising files in place, setting aside or purging duplicates, removing empty folders, deleting backed-up photos from the phone, restoring to the phone, mirroring deletions, automatic start when a drive is connected, scheduled runs, cloud, encryption, more than one remembered drive, Google Play, YAML config, custom extension lists.

The backup only ever grows. Photos deleted from the phone stay on the drive.

## 2. Decisions

### D1. Read the phone with MediaStore

| | MediaStore (chosen) | Folder picker | MANAGE_EXTERNAL_STORAGE |
|---|---|---|---|
| Coverage | Everything indexed as an image or video, in all shared folders | One folder per grant; storage root and `Download` cannot be picked **[doc]** | All shared files |
| Risk | Media hidden by `.nomedia` is missed | User forgets a folder | Far broader than needed |

MediaStore includes `DCIM`, `Pictures`, `Movies`, `Download`, and `Android/media`, where WhatsApp keeps its files. It classifies by file type, so no extension list is needed.

**Not covered, and the app must say so (section 10):**
- folders marked `.nomedia`, such as WhatsApp's "Sent" folders **[?: check on the phone]**
- files private to an app, and Samsung's Secure Folder, which is a separate profile
- items in the bin
- cloud-only items (Google Photos after "Free up space", OneDrive): their bytes are not on the phone

### D2. Exact original bytes
Opening a photo or video normally can return **altered bytes with no error**:
- **Location removed.** Without `ACCESS_MEDIA_LOCATION`, Android blanks GPS data in photos, and location boxes in videos too **[src]**. `MediaStore.setRequireOriginal(uri)` turns silent stripping into an exception **[doc, src]**.
- **Video converted.** Android 12+ can convert HEVC to H.264 on opening. It is off by default but can be switched on by developer options or the platform **[doc]**. `EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT` prevents it; its documentation names off-device backup as a use **[src]**.

So every read uses **both**, through one function:
```kotlin
val opts = Bundle().apply { putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true) }
resolver.openTypedAssetFileDescriptor(MediaStore.setRequireOriginal(uri), "*/*", opts)
```
Never fall back to a plain open. HEIC, HEVC and Samsung motion photos (a video appended to the image file) then need no special handling: the file is copied byte for byte.

### D3. Full photo access is required
Android 14+ lets the user grant "selected photos" only. A backup of a selection could be mistaken for a complete one, so the app **does not run** with partial access. Full access means `READ_MEDIA_IMAGES` **and** `READ_MEDIA_VIDEO` **and** `ACCESS_MEDIA_LOCATION` are all granted. (Google's sample uses "or"; that is wrong here.) Declaring `READ_MEDIA_VISUAL_USER_SELECTED` keeps partial access distinguishable: without it, Android temporarily reports the first two as granted **[doc]**. Request all four together. Check on resume, before scanning, before copying and after copying. Never store the result.

### D4. Write to the drive with the system folder picker (SAF)
- Android lets apps pick any folder on a **USB** drive, **including its root**. The rule is explicit in AOSP 11 to 16 **[src]**. Roots of internal storage and SD cards are blocked. Whether One UI matches is **[?]**.
- AOSP does not expose USB drives as ordinary shared storage: they usually do not appear in `StorageManager.getStorageVolumes()` or MediaStore **[src]**. Do not depend on those, on mount broadcasts, or on file paths to find the drive.
- The user picks the drive once. The app takes a persistable read/write grant and creates **`Media Organiser Backup`** in it, unless the picked folder is, or contains, an existing backup, which it then reuses.
- The grant covers whatever was picked, possibly the whole drive. The app touches only its own backup folder.
- Accept only the authority `com.android.externalstorage.documents`. Use `DocumentsContract` directly.

Provider behaviour **[src]** that the code must handle:
- `createDocument` and `renameDocument` silently choose another name if the name is taken, and replace illegal characters. Compare the returned name.
- `moveDocument` is a rename; it throws if the target exists.
- `deleteDocument` on a folder is recursive. Never call it on a folder.
- A failed listing can look like an empty folder.

### D5. The phone can never be the destination
`checkDestination` (section 5) uses the root ID, the part of the tree document ID before `:`.
- `primary` or `home` → **rejected**: "That is the phone's own storage."
- The picked folder is the volume's root → accepted. AOSP allows this only for USB.
- The volume is not in `getStorageVolumes()` → accepted: it is not storage the phone treats as its own.
- Otherwise it could be a memory card in the phone → ask "Is <name> the drive you just connected?" and require an explicit yes. (The S23+ has no card slot, so this should be rare. The emulator's virtual disk takes this path.)

The destination volume is **always excluded from the source**. This is essential: a volume visible to the phone is indexed by MediaStore **[emu]**, so the app would otherwise back up its own backup. MediaStore's volume name is the root ID in lowercase. Every other volume from `MediaStore.getExternalVolumeNames()` is a source, including a memory card.

### D6. Recognising the drive again
The tree URI contains the filesystem's ID, so the saved grant works again when the same drive returns. The app also compares the random backup ID stored on the drive with the one it remembers. If the ID is missing or different (reformatted, folder moved), it does not write; it asks the user to choose the drive again. Choosing another drive replaces the remembered one.

### D7. Drive formats: test capabilities, do not guess

| Format | Expected on the S23+ |
|---|---|
| exFAT | Works. Samsung lists it as supported, and it mounts on the emulator **[emu]**. **Primary target.** AOSP accepts it on GPT disks **[src]** |
| FAT32 | Works, but no file of 4 GiB or more |
| NTFS | AOSP refuses it **[src]**. Samsung lists only FAT32 and exFAT; owners report read-only or no access **[?]** |
| APFS, HFS+ (Mac) | Not mounted by AOSP **[src]**, not listed by Samsung |

An unsupported drive never appears in the picker. Android may show "Issue with <drive>. Tap to fix" or "<drive> detected. Tap to set up" **[src]**. **Those lead to erasing the drive.** This can also happen to a **good** drive after a disconnect: Android checks the filesystem before mounting, and AOSP gives up after 45 seconds **[src]**, which a large disk may exceed. The remedy is to repair it on a computer (Disk Utility → First Aid, or `chkdsk` on Windows), not on the phone. The app's help text must say: "Do not tap 'fix', 'set up' or 'format' if the drive has files you want to keep. They erase it."

Checks on the chosen drive:
- **Writable:** create, sync and delete a probe file. Failure → "This drive is read-only on this phone." This also covers read-only NTFS and damaged drives.
- **4 GiB limit:** on the probe, `Os.lseek(fd, 4294967296, SEEK_SET)`. On a directly opened FAT32 file it fails with `EINVAL` and writes nothing **[emu]**. (It also fails on an exFAT volume smaller than 4 GiB **[emu]**, where the answer is equally true.) Success proves nothing, because it also succeeds through Android's FUSE layer on FAT32 **[emu]**. The real limit then shows as an error at write **or only at `fsync`** **[emu]**, so sync errors must never be ignored.
- **Free space:** `Os.fstatvfs` on an open file on the drive: `f_bavail * f_frsize`. The provider itself reports -1 **[emu]**.

### D8. Copying safely
Each file: write under a temporary name → `fsync` → read back and compare SHA-256 → rename → move into the date folder (section 8). The date folder never contains an unfinished file.

**What verification proves.** The SHA-256 is computed from the bytes read from the phone and compared with the bytes read back. This catches write errors, truncation and app bugs. It does **not** prove the data is on the disk, because Android may answer from memory, and Android 15's public API has no call to drop that cache. The UI therefore says "copied and read back", never "guaranteed".

The honest test is to reconnect the drive and read everything again. **Check backup** (section 9) does that.

**Cost.** Writing is limited by the drive: roughly 17 minutes per 100 GB at 100 MB/s. Reading back takes up to as long again, less when served from memory. Reviews report USB 3.2 Gen 1 on the S23+; a USB 2 cable limits it to about 35-40 MB/s, or about 45 minutes per 100 GB. These are estimates; record real figures.

### D9. An index on the drive makes later runs fast
See section 6. The index is on the drive, not the phone, so it survives reinstalling the app and serves several phones. For good copies it is only a shortcut: if lost or damaged, the app compares file contents instead. It is slower but correct. Knowledge about **bad** copies is not a shortcut, so it is also kept on the phone (D16).

### D10. Identical content is stored once
If the same bytes exist in several places on the phone, one copy is stored and **every** original path is recorded in the index. Storing them all would waste space, and make renamed photos look new.

### D11. Original dates and paths go in the index
SAF has no way to set a modification time: it has no operation for it, and `DocumentsProvider.update` is final and always throws **[src]**. Android 15's public `Os` class has no call for it either. Copies therefore show the **backup date** as their file date. EXIF and video metadata inside the files are unchanged. The original path, modification time and capture time are recorded in the index, a tab-separated text file that opens in a spreadsheet.

### D12. Foreground service
A `dataSync` foreground service runs scan and copy, started by a tap, with a partial wake lock. With target SDK 35, Android allows 6 hours in the background per 24 hours; opening the app resets the timer **[doc]**. On timeout the run stops cleanly as incomplete, and the next run continues.

Samsung states that since One UI 6, foreground services of apps targeting Android 14+ work as intended if they follow Android's rules. Unused apps can still be put to sleep, but this app is only used while open or running. If runs die on the phone, add the app to Settings → Battery → Background usage limits → Never sleeping apps.

### D13. Removing the drive may kill the app
When a volume is unmounted or pulled out, Android signals every process with files open on it, escalating from interrupt to kill. This was observed for both eject and sudden removal **[src, emu]**. The app cannot rely on showing an error. Safety comes from D8 and a note on the phone saying a run had started (section 9).

### D14. Disconnects and stalls
**Disconnect.** The run stops at once and never resumes by itself, even if the drive returns seconds later: open files are dead, and the filesystem may have been damaged. The user reconnects and taps Scan. Finished files are recognised, so only the interrupted file and the rest are copied.

**Do not trust the last files.** After a sudden disconnect, a disk can lose data it had already reported as saved. When a run did not close its index properly (6.1), the next scan re-reads the last 8 GiB of files which that run recorded and compares their SHA-256. A damaged one stays on the drive, is reported from then on (D16), and the original is copied again. **[fix]** The limit was the last 60 seconds, which a clock change could defeat. What a disconnect can lose is limited by the amount of data, not by time; 8 GiB is more than a minute of copying at up to 140 MB/s, and takes about 90 seconds to re-read at 100 MB/s.

**Stall.** A blocked read or write cannot be interrupted by an app, and cancelling only takes effect when the call returns.
- After 15 seconds without a completed drive call, show "The drive is not responding. Waiting...". A sleeping hard disk may need several seconds to start, so this is not an error.
- After 60 seconds, also offer **Stop waiting**. It ends the run as `DRIVE_NOT_RESPONDING` and abandons the blocked thread. That thread must do nothing further to the drive if its call ever returns.
- Until that thread ends, no new run can start: "Unplug the drive and connect it again. If this message stays, close and reopen the app."

**Repeated failures.** Three drive I/O errors or failed read-backs, counted together, stop a run as `DRIVE_FAULTY`. Every message about a disconnect, stall or fault adds: "Try another cable or a powered USB hub. If it also disconnects on a computer, do not rely on this drive."

### D15. Platform
`targetSdk 35`, `compileSdk 35`, `minSdk 33`: the S23+ shipped with Android 13, and this removes the older, broader `READ_EXTERNAL_STORAGE` permission and an untested code path. Keep all other versions, module names and the application ID.

### D16. A copy found bad is never trusted again [fix]
A read that proves a copy damaged or unreadable produces a **finding**. Check backup and the scan use the same mechanism:

1. **At once, on the phone.** The finding is appended to `filesDir/findings.tsv` and synced before the next file is read. The drive may be about to disconnect, be read-only, or be failing, so the drive is the wrong place for the first record. Check backup still writes nothing on the drive.
2. **At the next backup run, on the drive.** The run's index file gets a `D` record for each finding that the drive's index lacks. This makes it known to other phones and after reinstalling.

A finding names one `F` record exactly: path, SHA-256 and copy time. It therefore means the same in any order and on any clock, and a new copy that is later stored at the same path is not affected. Neither place is ever cleaned up: a finding whose `F` record is no longer current has no effect. If a `D` record is lost on the drive, the phone writes it again.

**A finding is permanent for that copy**, even if it could be read later: a copy that reads correctly only sometimes is not a backup. Known bad copies are not read again, so three bad files cannot stop every later scan or check.

**Accepted limit [fix 2]: a finding does not prove damage.** If every read fails while Android keeps the drive mounted, intact copies get findings, up to three in each attempt. Such a drive cannot be told apart from one with unreadable files. Dropping or delaying these findings could let a later scan count a file that really is unreadable, so they stay immediate and permanent. The cost is extra copies. Instead, no text may claim that a listed copy is certainly damaged (section 10). A finding does not record whether the copy was damaged or unreadable, so the texts about old findings are true for both.

The app cannot tell damage from a same-size edit that the user made on a computer. It treats both as bad, which costs one extra copy. Someone who edited the file renames it on the computer; under the new name it is the user's own file and is no longer listed.

Rejected: only on the drive (lost if the check ends in a disconnect, which is when it matters most); only on the phone (a new phone would trust the bad copy); only on the screen (the defect); deleting or renaming the bad copy (rule 2).

### D17. Check again before saying "complete" [fix]
A summary can be hours old, and polling cannot see a drive that was away while Android had frozen the app. So a run that had a summary lists the backup folder **once more, after its last copy**, and compares path and size of every file the headline counts on: those the plan relied on and those just copied. This is one query per folder and opens no file, the same as the drive part of a scan: expected seconds to a minute for tens of thousands of files **[?: measure]**. Doing it at the end covers both the time at the summary and the copying itself.

At Start, the names of the run files must still be those the scan read. If not, another phone used the drive, and nothing is copied.

Same-size changes are not visible in a listing. Only Check backup finds those.

### D18. The file itself, not MediaStore's record, decides whether a photo changed [fix]
An app that edits a photo by path may not tell MediaStore, which then keeps the old size, time and generation. So the planner asks the file system for each file's size and modification time, and uses them **instead of** MediaStore's in everything that follows, including the `S` record.

- **Cost.** Opening tens of thousands of files through MediaStore could take minutes. Android 11+ allows direct paths, and the `DATA` column is documented as a valid path for existing files **[doc]**. `Os.stat` on it opens nothing and reads no contents. The answer comes from the real file **[src]**. Expected well under a minute **[?: measure]**.
- **Old records** hold MediaStore's values, which normally equal the file's, in the same unit (whole seconds). They keep working, with no format change. Where they differ, the file is hashed once, and the new `S` record holds the real values.
- **Not caught:** an edit that keeps both the size and the modification second while MediaStore's generation is out of date. Android also caches file attributes **[src]**; a change made underneath that cache could be missed. Both are listed in section 14.

## 3. Python defects and intended behaviour

| # | Defect | Here |
|---|---|---|
| P1 | Compact names (`IMG_20240315`) never parse | Parse them |
| P2 | Scan order decides which duplicate is kept | Deterministic rule (6.3) |
| P3 | Dry run and real run disagree | One plan for both |
| P5 | All empty files count as duplicates of each other | Empty files are listed, never copied or matched |
| P6 | An invalid `DateTimeOriginal` stops the search | Try each tag |
| P7 | Only the first match per filename pattern is tried | Try every match |
| P8 | Patterns match inside longer numbers | Digit boundaries and a plausible range |
| P9 | HEIC EXIF is not read | Read it with ExifInterface |
| P11 | Unreadable files are logged but not reported | Reported, and the backup is incomplete |
| P13 | Checking a name and writing are separate steps; a file can be overwritten | `moveDocument` refuses existing names |
| P14 | `.tif`, `.heif`, `.3gp` ignored | MediaStore decides what is media |
| P16 | `safe_copy_file` writes straight to the final name with no verification | Section 8 |
| P17 | A file with no usable date is left out | Copied to `Undated` |

P4, P10 and P12 (empty folders, duplicate deletion) no longer apply. `tests/test_organizer.py` imports a missing module (P15); do not use it as a specification.

## 4. Project structure

```
android/
  core/  plain Kotlin JVM: no Android, coroutine or other dependency
    src/main/kotlin/io/github/alexliz/mediaorganiser/core/
      Model.kt  PhoneMedia.kt  Drive.kt  Destination.kt  DateResolver.kt
      SafeName.kt  BackupFolder.kt  BackupIndex.kt  Findings.kt [fix]
      Planner.kt  Copier.kt  BackupChecker.kt
    src/test/kotlin/...  tests, FakePhone, FakeDrive
  app/
    src/main/kotlin/io/github/alexliz/mediaorganiser/
      MediaOrganiserApp.kt  MainActivity.kt
      phone/MediaStorePhone.kt  phone/PhotoAccess.kt
      drive/SafDrive.kt  drive/DriveChooser.kt
      run/RunController.kt  run/MonitoredDrive.kt  run/BackupService.kt  run/Journal.kt
      run/FindingFile.kt [fix]
      ui/MainViewModel.kt  ui/Screens.kt  ui/Theme.kt
```

Versions stay as in `gradle/libs.versions.toml`: Gradle 8.11.1, JDK 17, AGP 8.10.1, Kotlin 2.1.21, Compose BOM 2025.06.01. No dependency injection, navigation, database or JSON library.

**Manifest permissions:** `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED`, `ACCESS_MEDIA_LOCATION`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WAKE_LOCK`. No internet, all-files or media-write permission. Service: `exported="false"`, `foregroundServiceType="dataSync"`. Keep `allowBackup="false"`.

## 5. Core interfaces

All calls block; run them off the main thread.

```kotlin
data class PhoneItem(
    val uri: String, val volume: String,
    val path: String,                  // RELATIVE_PATH + DISPLAY_NAME
    val name: String, val isVideo: Boolean, val size: Long,
    val modifiedSeconds: Long?, val generation: Long, val volumeVersion: String,
    val takenMillis: Long?)

data class Issue(val path: String, val message: String)
data class PhoneListing(val items: List<PhoneItem>, val binned: Int?, val pending: Int?, val issues: List<Issue>)
data class ExifDates(val original: String?, val digitized: String?, val dateTime: String?)

class PhoneException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface PhoneMedia {                 // read-only by design
    fun list(cancel: Cancellation, onFound: (Int) -> Unit): PhoneListing
    fun open(item: PhoneItem): PhoneFile
    fun stamp(item: PhoneItem): Stamp          // [fix] reads no contents; PhoneException if impossible
    fun readExif(item: PhoneItem): ExifDates   // all null if absent or unparseable
}
interface PhoneFile : Closeable {
    val input: InputStream
    fun stamp(): Stamp                 // from fstat on the open file
}
data class Stamp(val size: Long, val modifiedMillis: Long)

@JvmInline value class DocId(val value: String)
data class DriveEntry(val id: DocId, val name: String, val isFolder: Boolean, val size: Long)
enum class DriveError { GONE, FULL, FILE_TOO_LARGE, NAME_TAKEN, READ_ONLY, IO }
class DriveException(val error: DriveError, message: String, cause: Throwable? = null) : Exception(message, cause)
data class Space(val freeBytes: Long, val blockBytes: Long)
interface DriveOutput : Closeable { val stream: OutputStream; fun sync() }   // sync must throw on failure

interface Drive {
    val root: DocId                    // the backup folder
    fun isPresent(): Boolean
    fun list(folder: DocId): List<DriveEntry>
    fun find(folder: DocId, name: String): DriveEntry?       // direct lookup, ignoring case
    fun createFolder(parent: DocId, name: String): DriveEntry
    fun createFile(parent: DocId, name: String): DriveEntry  // NAME_TAKEN if the name was altered
    fun openRead(id: DocId): InputStream
    fun openWrite(id: DocId): DriveOutput
    fun rename(id: DocId, newName: String): DriveEntry       // NAME_TAKEN if the name was altered
    fun move(id: DocId, from: DocId, to: DocId): DriveEntry  // NAME_TAKEN if the target exists
    fun deleteFile(id: DocId)                                // must refuse folders
    fun space(fileOnDrive: DocId): Space
    fun refusesLargeFiles(probe: DocId): Boolean             // true only when proven
}

fun interface Cancellation { fun isCancelled(): Boolean }
class CancelledException : Exception()
class BackupException(message: String) : Exception(message)      // the message is written for the user

enum class DestinationCheck { OK, ASK_USER, IS_PHONE, UNSUPPORTED }
fun checkDestination(authority: String?, treeDocumentId: String, sharedVolumeIds: Set<String>): DestinationCheck
```

**MediaStorePhone**
- Query `Images` and `Video` separately for each source volume with `getContentUri(volume)`. A null cursor or exception for a volume is an `Issue`; never treat it as zero items.
- By default MediaStore leaves out binned and pending items. Count them with `QUERY_ARG_MATCH_TRASHED` / `QUERY_ARG_MATCH_PENDING` set to `MATCH_ONLY`; if that fails, use null.
- Get `volumeVersion` from `MediaStore.getVersion(context, volume)`.
- **[fix]** `stamp`: `list` also reads `MediaColumns.DATA` and remembers the path of each URI inside this class (`PhoneItem` does not change). `stamp` calls `Os.stat` on that path. If there is no path or the call fails, use `open(item).use { it.stamp() }`. If that fails too, throw `PhoneException`.

**SafDrive**
- Build URIs with `buildDocumentUriUsingTree`. List with one query per folder. A null cursor, `EXTRA_ERROR` or `EXTRA_LOADING` throws `IO`.
- When the drive is missing, the provider may return null or throw `FileNotFoundException`, `IllegalArgumentException` or `SecurityException` **[src]**. After any failure call `isPresent()` (query the tree root) and report `GONE` if it is false.
- Map `ENOSPC` to `FULL`, `EFBIG` to `FILE_TOO_LARGE`, `EROFS` to `READ_ONLY`, everything else to `IO`.
- Create files as `application/octet-stream`; this keeps the requested extension **[src]**.
- `find` builds the child's document ID directly (`parentId/name`, or `parentIdname` when the parent is the volume root and ends in `:`).
- Close every descriptor promptly. An open one gets the app killed on eject.
- One instance belongs to one connection. After `watchConnection()` it keeps the backup's ID file open until `close()`, so that `isPresent()` notices a drive that dropped out and came back. **[fix]** The controller calls it at the start of a scan and a check too, not only of a copy; a dropout must not look like a damaged file. It must do nothing if it is already watching, because a scan without new files goes on to `copy`, which calls it again.

## 6. The backup folder and its index

```
Media Organiser Backup/
  2024/03/20240315_143022.jpg
  Undated/...
  .media-organiser/
    backup.txt                          media-organiser-backup <tab> 1 <tab> <random UUID>
    incoming/                           temporary files only
    runs/20261228-143022-1a2b3c4d.tsv   one index file per run
```

If `backup.txt` has a higher format number, stop: "This backup was made by a newer version of the app."

**The format number stays 1 [fix].** Old index files need no conversion. Raising the number would mean overwriting `backup.txt`, which rule 2 forbids. The cost: an old build of this app ignores `D` records as damaged lines and would trust the bad copy, so update the app on every phone that uses the drive.

### 6.1 Index files
Each run writes **its own new file** and never modifies earlier ones, so an interruption can damage only the current run's records. UTF-8, one record per line, tab-separated, with `\`, tab, CR and LF escaped. The last field is the CRC-32 of the rest of the line.

```
E                                                                     last line: the run closed normally
F  path  size  sha256  copiedAtMillis  dateSource                     a file in the backup
S  sha256  size  deviceId  phoneModel  volume  originalPath
   modifiedSeconds  takenMillis  volumeVersion  generation             where it came from on a phone
D  path  sha256  copiedAtMillis                                        [fix] the copy of exactly this F record is bad
```

```kotlin
data class StoredFile(val path: String, val size: Long, val sha256: String, val copiedAtMillis: Long, val dateSource: DateSource?)
data class SourceRecord(val sha256: String, val deviceId: String, val phoneModel: String, val item: PhoneItem)
class BackupIndex(val files: Map<String, StoredFile>, val sources: Collection<SourceRecord>,
                  val suspect: Set<String>,             // paths to re-read, see below
                  val damaged: Set<String>,             // [fix] paths whose current F record has a finding
                  val findings: Set<Finding>,           // [fix] the D records on the drive
                  val damagedLines: Int) {
    companion object {                                  // run files oldest first; logged: findings from the phone
        fun parse(runFiles: List<List<String>>, logged: Collection<Finding> = emptyList()): BackupIndex
    }
}
class IndexWriter(private val out: DriveOutput, private val now: () -> Long) : Closeable {
    fun add(file: StoredFile); fun add(source: SourceRecord); fun add(finding: Finding)
    fun sync(); fun finish()                            // finish writes E and syncs
}

// Findings.kt [fix]
data class Finding(val path: String, val sha256: String, val copiedAtMillis: Long) {
    fun toLine(): String                                // the D line, with its CRC, without a line break
    companion object { fun parse(line: String): Finding? }
}
class FindingNotSaved(cause: Throwable) : Exception(cause)
interface FindingLog {
    fun all(): List<Finding>                            // BackupException if the list cannot be read
    fun add(finding: Finding)                           // returns only once it is safely stored; else FindingNotSaved
}
```

- Ignore and count lines with a bad CRC or field count. Later records win for the same path or source.
- The **current record** of a path, ignoring case, is its last `F` record.
- **Damaged paths [fix]:** a path is in `damaged` if a finding, from a `D` record or from `logged`, has the path (ignoring case), SHA-256 and `copiedAtMillis` of its current record. Collect all findings before deciding, so that their position does not matter. Never fall back to an older `F` record of the same path: it describes a file that is no longer there.
- **Suspect files [fix]:** a run file is *unclosed* if its last line is not `E` or if any of its lines is damaged. In an unclosed run file, go back from the last `F` record, adding up sizes, until the total exceeds 8 GiB; all those files, including the one that passes the limit, are suspect. No clock is involved. A path stops being suspect when a later run file has an `F` record for it (which is suspect itself if that run is unclosed) or when it is in `damaged`.
- The planner re-reads suspect files. If the SHA-256 matches, the unchanged `F` record goes to `adopted`; writing it settles the matter for later runs. If not, or if the file cannot be read, that is a finding (D16). **Never write an `F` record with the SHA-256 of a damaged file.**
- **Names [fix]:** a run file is named by UTC time, and names decide the order. If the time part is not later than the highest one in `runs/` (consider only names of the form `yyyyMMdd-HHmmss-xxxxxxxx.tsv`), use that one plus one second. Otherwise a clock that is wrong or was set back would make an old record the current one.
- Write `E` after every run that can still write, including cancelled ones.
- Write an `S` record only after its content has an `F` record. Sync every 20 records or 5 seconds, and at the end. A lost `F` or `S` record costs time on the next run, not data. A lost `D` record is written again from the phone's list.
- `deviceId`: the first 16 hex digits of SHA-256(`"media-organiser:" + ANDROID_ID`). It survives reinstalling with the same signing key. If it changes, files are compared by content.

**The phone's list [fix].** `FindingFile` in `app` implements `FindingLog` on `filesDir/findings.tsv`.
- `add` does nothing if the finding is already listed. Otherwise it appends a line break, the `D` line and a line break in one write, then syncs. The leading break keeps a line that was cut off by a crash from spoiling the next one. `all` ignores blank and damaged lines.
- If writing fails, `add` keeps the finding in memory, so scans in the same process still know it, and throws `FindingNotSaved`. Each later `add` first tries to write what is still only in memory.
- One instance per process, synchronized. It needs no backup ID: a finding only applies where exactly the same `F` record exists.

### 6.2 Scanning the drive
List the whole backup folder except `.media-organiser`. Ignore `.DS_Store`, `Thumbs.db` and names starting `._`. If a folder should contain recorded files but none are listed, `find` one of them. If it exists, the listing is unreliable: fail the scan.

For each file, the first rule that applies:
1. **[fix]** Its path is in `damaged`: add it to `plan.damaged`. Do not read it, do not count its content as present, and do not treat it as unlisted.
2. Its path is suspect: re-read it (6.1), even if its size changed. A match makes it present. After a mismatch or read error, call `isPresent()`; if that is false the drive is gone and the scan fails, without a finding. Otherwise call `findings.add` at once and add it to `plan.damaged`.
3. The current record of its path has the same size: it is **present**.
4. Otherwise it is **unlisted**. It may have been added, moved, edited or renamed on a computer, or its record was lost. The app makes no claim about it unless its whole content proves equal to a photo on the phone (6.3, step 3). An unlisted file that cannot be read is shown in `plan.damaged` for this scan, but there is no record to attach a finding to.

`plan.findings` holds a finding for every damaged path, old or new, that is not in `index.findings`. That includes findings from the phone's list.

Because findings are saved as they are made, a scan that is cancelled, disconnected or stopped by the third error does not lose them, and the next scan gets further.

### 6.3 Is this photo already backed up?
**[fix]** First replace each item's `size` and `modifiedSeconds` with those from `phone.stamp(item)`, with the time in whole seconds rounded down. A time of 0 or less becomes null. If `stamp` fails, the item is an issue and is not considered further. Size 0 means empty. Check for cancellation before each item, and report `ScanProgress.Phone(n)` every 100 items.

For each non-empty phone item:
1. **Fast match.** An `S` record with the same device, volume, path, size, modification time, volume version and generation gives its SHA-256. If a present file has that SHA-256, the item is backed up. Nothing is read. (Generation is MediaStore's change counter, so an edit that preserves size and time is still noticed if MediaStore knows of it.)
2. **Certainly new.** Otherwise, if no present file, no unlisted file and no other unmatched phone item has the same size, it is new. It is hashed while being copied.
3. **By content.** Otherwise hash the phone file. If a present file has that SHA-256, it is backed up. If not, hash unlisted drive files of that size, each at most once; a match is adopted into the index where it is. If still unmatched, it is new.

**[fix]** For every distinct SHA-256 that made an item count as backed up, put one present file with that content in `relied`. Finally call `drive.isPresent()`; if it is false, fail the scan as `GONE`.

New items with the same SHA-256 form one job. Copy the one with a date in its filename, then the oldest, then the shortest path, then the lowest path in string order.

| Situation | Result |
|---|---|
| Photo edited on the phone | New content: copied as another file. The old version stays |
| Photo renamed or moved on the phone | Same content: not copied again; the new path is recorded |
| Second phone, same drive | Shares the backup; identical photos are stored once |
| App reinstalled | Choose the drive again; the existing backup is found |
| Backup files moved **within** the backup folder on a computer | Found by content and adopted |
| Backup files deleted or moved out of the folder | Copied again if still on the phone |
| Backup file edited on a computer, size changed | Left alone; the original is copied again |
| Drive disconnected during the last run | Finished files are kept, the last 8 GiB are re-read, the rest is copied |
| Index missing or damaged | Everything is compared by content. The app explains the slow scan |
| Backup file damaged but same size | **Not noticed by a normal run.** Check backup finds it. From then on **[fix]** the copy is never counted and always listed, and the original is copied again if it is still on the phone and no other good copy is on the drive |
| Damaged file deleted or renamed on a computer | No longer listed as damaged |
| File added on a computer, or edited there with a new size | Left alone; not called damaged by a scan |
| Photo edited on the phone, MediaStore not told | **[fix]** Noticed by its real size or time (D18) |

## 7. Dates, folders and names

```kotlin
enum class DateSource { EXIF, FILENAME, METADATA, MODIFIED }
data class MediaDate(val date: LocalDate, val source: DateSource)
class DateResolver(private val today: LocalDate, private val zone: ZoneId) {
    fun resolve(item: PhoneItem, exif: ExifDates?): MediaDate?   // null means Undated
}
enum class FolderMode { YEAR, YEAR_MONTH, YEAR_MONTH_DAY }
```

Order: EXIF (images only), filename, MediaStore's `DATE_TAKEN`, modification time. `DATE_TAKEN` is an addition to the Python rules: it gives videos without a date in their name the recording date from their metadata. Accept only real dates from 1970-01-01 to `today + 1 day`; otherwise try the next candidate.

- **EXIF:** original, digitized, then dateTime. Parse the date part of `yyyy:MM:dd HH:mm:ss` exactly as written, without time zone conversion.
- **Filename** without extension: patterns in this order, trying every match of each:
  1. `(?<!\d)(\d{4})[-_](\d{2})[-_](\d{2})(?!\d)` as year, month, day
  2. `(?<!\d)(\d{4})(\d{2})(\d{2})(?:(?!\d)|(?=(?:[01]\d|2[0-3])[0-5]\d[0-5]\d(?:\d{3})?(?!\d)))` as year, month, day, optionally followed by a time
  3. `(?<!\d)(\d{2})[-_](\d{2})[-_](\d{4})(?!\d)` as **day, month**, year, as in Python
- **DATE_TAKEN and modification time** use `zone`.

Folders: `2024`, `2024/03` or `2024/03/15`, or `Undated`. Dates are resolved when copying, so EXIF is read only for new files. Changing the mode affects new copies only.

**SafeName** makes names valid on FAT32, exFAT and Windows: replace control characters, DEL and `" * / : < > ? \ |` with `_`; remove trailing dots and spaces (Android drops trailing dots on FAT **[emu]**); prefix `_` to reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`-`COM9`, `LPT1`-`LPT9`, with or without extension); prefix `_` to a leading dot; shorten to 200 UTF-8 bytes, keeping the extension and never splitting a character; use `file` if nothing is left. Compare names ignoring case (`Locale.ROOT`). The index keeps the original name.

## 8. Planning and copying

```kotlin
data class CopyJob(val items: List<PhoneItem>, val sha256: String?)   // the first item is copied
data class Link(val item: PhoneItem, val sha256: String)              // content on the drive, record missing or old
data class BackupPlan(
    val scannedAtMillis: Long, val listing: PhoneListing,
    val jobs: List<CopyJob>, val alreadyBackedUp: Int,
    val links: List<Link>, val adopted: List<StoredFile>, val damaged: List<String>,
    val findings: List<Finding>,                 // [fix] to be written to the drive as D records
    val relied: Map<String, Long>,               // [fix] path to size of the copies that earlier backups rest on
    val runFiles: Set<String>,                   // [fix] names in runs/ that this plan is based on
    val empty: List<PhoneItem>, val tooLarge: List<PhoneItem>, val issues: List<Issue>,
    val bytesNeeded: Long, val space: Space, val occupiedNames: Map<String, Set<String>>)

sealed interface ScanProgress {
    data class Phone(val found: Int) : ScanProgress
    data class DriveFiles(val found: Int) : ScanProgress
    data class Comparing(val bytesDone: Long, val bytesTotal: Long?) : ScanProgress
}
class Planner(private val phone: PhoneMedia, private val drive: Drive, private val deviceId: String,
              private val findings: FindingLog, private val now: () -> Long = System::currentTimeMillis) {
    fun plan(cancel: Cancellation, onProgress: (ScanProgress) -> Unit): BackupPlan
}

enum class StopReason { CANCELLED, DRIVE_GONE, DRIVE_FULL, DRIVE_READ_ONLY, DRIVE_FAULTY, DRIVE_NOT_RESPONDING, INDEX_NOT_SAVED, TIME_LIMIT,
                  BACKUP_CHANGED, FINDING_NOT_SAVED }                     // [fix] the last one only for a check
enum class Outcome { COPIED, FAILED, NOT_ATTEMPTED }
data class ItemResult(val item: PhoneItem, val outcome: Outcome, val drivePath: String?, val message: String?)
data class BackupResult(val plan: BackupPlan, val items: List<ItemResult>, val bytesCopied: Long,
                        val stopped: StopReason?, val accessStillFull: Boolean) {
    val isComplete: Boolean
}
interface CopyListener { fun onProgress(done: Int, total: Int, bytesDone: Long, bytesTotal: Long, current: String) }
class Copier(private val phone: PhoneMedia, private val drive: Drive, private val dates: DateResolver, private val mode: FolderMode,
             private val deviceId: String, private val phoneModel: String, private val now: () -> Long = System::currentTimeMillis) {
    fun run(plan: BackupPlan, cancel: Cancellation, listener: CopyListener): BackupResult
}
```

**Before planning:** check the backup ID, delete leftover **files** in `incoming/`, and run the probe tests (D7). This happens when the user taps Scan and touches only the app's own folder.

**Space.** `bytesNeeded` is the sum of file sizes, each rounded up to `blockBytes`, plus 64 MiB. If it exceeds free space, **Start backup** is disabled and the summary shows both figures. If large files are proven impossible, items of 4 GiB or more go to `tooLarge`.

**Order of a run [fix]**
1. If there are no jobs, links, `adopted` records or findings, write nothing and return.
2. List `runs/`. If the names differ from `plan.runFiles`, return `BACKUP_CHANGED`. Nothing has been written yet.
3. Create the run file (naming rule in 6.1). Write the `D` records, then `adopted`, then links.
4. Run the jobs.
5. Sync the run file. If the plan had jobs and nothing stopped the run, list the backup folder again (D17). Every path in `plan.relied`, and every file this run copied, must be there with its size, ignoring case. If one is not, the result is `BACKUP_CHANGED`. If the listing fails, it is `DRIVE_GONE` when the drive is gone and `DRIVE_FAULTY` otherwise. Cancelling here gives `CANCELLED`. This listing does not use the index, and it never retries: a doubtful listing must not end in the complete headline.
6. Write `E` and close the run file, unless the drive is gone. `E` comes after the listing, so that a disconnect during the listing leaves the run unclosed and the next scan re-reads the newest files.

A run without jobs skips the listing, because it follows its scan at once on the same watched connection.

**Each job**
1. Open the phone file and take its `Stamp`.
2. Create `incoming/<number>.partial`. Copy with a 1 MiB buffer, hashing as it reads. Check cancellation per buffer.
3. `sync()`, then close. Any error fails the job.
4. Take the `Stamp` again. If it changed, or the byte count differs from its size, fail: "Changed while being copied."
5. If the planner already hashed the item, compare; a difference also means it changed.
6. Read the temporary file back. A SHA-256 mismatch fails the job; the third mismatch in a run stops it with `DRIVE_FAULTY`.
7. Resolve the date, create the folder, and choose a free name (`name`, `name_1`, ...).
8. `rename` inside `incoming/`, then `move` to the date folder. On `NAME_TAKEN`, try the next suffix, up to 50.
9. `find` the final file and check its size. Then write the `F` record and one `S` record per item in the job.

If step 8 throws, look first: if the target exists with the right size and the source is gone, it succeeded. On failure or cancellation, delete the temporary file if possible; otherwise the next scan removes it.

**Errors.** One failed file does not stop the run. `GONE`, `FULL` and `READ_ONLY` do, and so does the third drive fault, counting `IO` errors and failed read-backs together; the rest become `NOT_ATTEMPTED`. Android remounts a drive read-only after some errors, so `READ_ONLY` can appear mid-run. After any drive error, `isPresent()` must also confirm the backup ID, so that a drive that dropped out and returned is noticed. Phone-side read errors never count as drive errors. If the index cannot be written, stop after the current file with `INDEX_NOT_SAVED`, or with `DRIVE_GONE`, `DRIVE_FULL` or `DRIVE_READ_ONLY` if that is the cause.

**`isComplete`** describes the current phone items, so `damaged` files whose originals were copied again do not prevent it, but they are always listed. It is true only if: not stopped; no failed or unattempted item; `tooLarge` and all issues are empty; photo access was still full at the end; the index was saved; and the final listing (step 5) found every file. The last two need no extra field, because they set `stopped`. Empty files do not prevent completion but are always shown.

If the plan has no jobs, skip the summary, write any findings, `links` and `adopted` records, and go to the result.

**Cannot be undone:** nothing on the phone changes, so there is nothing to undo there. Files added to the drive can be deleted on a computer.

## 9. Service, state, journal and checking

```kotlin
sealed interface RunState {
    data object Idle : RunState
    data class Scanning(val progress: ScanProgress, val stall: Stall = Stall.NONE) : RunState
    data class Summary(val plan: BackupPlan) : RunState
    data class Copying(val done: Int, val total: Int, val bytesDone: Long, val bytesTotal: Long,
                       val current: String, val cancelling: Boolean, val stall: Stall = Stall.NONE) : RunState
    data class Finished(val result: BackupResult) : RunState
    data class Checking(val bytesDone: Long, val bytesTotal: Long, val stall: Stall = Stall.NONE) : RunState
    data class Checked(val report: CheckReport) : RunState
    data class Failed(val message: String) : RunState
}
enum class Stall { NONE, WAITING, CAN_ABANDON }   // Scanning and Checking carry it too
class RunController {                  // one instance, held by MediaOrganiserApp
    val state: StateFlow<RunState>
    fun scan(); fun start(plan: BackupPlan); fun check(); fun cancel(); fun stopWaiting(); fun reset()
}
data class CheckReport(val checked: Int, val damaged: List<String>, val missing: List<String>,
                       val unreadable: List<String>, val replaced: List<String>, val stopped: StopReason?)
class BackupChecker(private val drive: Drive, private val findings: FindingLog, private val onProblem: () -> Unit = {}) {
    fun check(cancel: Cancellation, onProgress: (Long, Long) -> Unit): CheckReport
}
```

- As built, the controller gets everything from Android through the interface `RunEnvironment` (access, drive, phone, service start, texts), has `cancel(reason)` for the time limit, starts work only when the service calls `onForeground(true)`, and publishes `lastRun` from the journal.
- The controller owns one worker. The service supplies the foreground lifetime, notification and wake lock. Refuse a second start. `start` is ignored unless `plan` is the one in `Summary`.
- **Stall watch:** `MonitoredDrive` wraps `Drive`, including its streams, and records when each call starts and ends. A separate coroutine reads this once a second and updates `stall`. After `stopWaiting()` every further call on that instance throws `GONE`, so the abandoned thread can write nothing more. Run the work on its own thread, not a shared pool.
- A plan is dropped (`Failed`) if the drive is found unreachable while the summary is shown; this is polled every 2 seconds. It is a convenience. The guarantee is D17.
- Set the state first, then start the service. If the foreground start is refused, go to `Failed` and copy nothing.
- Return `START_NOT_STICKY`. Release the wake lock in `finally`; acquire it with a 6-hour timeout. A run never resumes by itself.
- `onTimeout(startId, fgsType)`: cancel with `TIME_LIMIT`, then `stopSelf()` at once.
- The notification has a Cancel action and updates at most twice a second. Ask for notification permission at the first scan; refusal does not block it.
- Before leaving `Copying`, `Scanning` or `Checking`, close every file on the drive.

**Journal:** `filesDir/last-run.txt` holds `START time`, then `END time complete|incomplete copied failed`. `START` with no `END` at launch means the run was interrupted (possibly by D13). If it cannot be written, do not start copying.

**[fix]** A third line, `PROBLEMS`, means that bad copies were found after that run. Append it when `FindingLog.add` stores a new finding, when a check finds a missing or resized file (`onProblem`, at once, because these make no finding) **[fix 2]**, and when a check ends, or is abandoned, with a report that has problems. Write it only after a valid `END` line, once. If this fails, ignore it: it only affects the text on Home. `LastRun.Ended` gets `problemsSince: Boolean`. The next `START` replaces the file. `MediaOrganiserApp` creates one `FindingFile(file, onAdded = journal::problems)` and hands it to the controller as `RunEnvironment.findings`; the controller appends the line at the end of a check. `Journal`'s methods are synchronized. After every scan and check, read the journal again and update `lastRun`.

`FindingNotSaved` during a scan ends it with the existing message `JOURNAL_NOT_WRITTEN`.

**Check backup** reads every file in the index and compares its SHA-256. It writes nothing on the drive. Rules **[fix]**:
1. Read the index with `findings.all()`. Group the current records by SHA-256, and take the groups in order of their lowest path.
2. For each record, look up the file at its path:
   - no file: remember the path as *absent*
   - path in `damaged` (known before this check): do not read it. See rule 6
   - size differs from the record: add it to `damaged`. No finding is needed, because a scan does not count such a file either
   - otherwise read it. If the SHA-256 matches, the group has a good copy. If it differs, the file is damaged. If it cannot be read, it is unreadable.
3. After a mismatch or read error, call `isPresent()`. If it is false, stop with `DRIVE_GONE` and record nothing. Otherwise add the path to the report and call `findings.add` before going on. If that throws, stop with `FINDING_NOT_SAVED`.
4. At the end of a group, the absent paths go to `missing` only if the group has no good copy. So a file that was moved and then recognised by a scan is not reported, and neither is a bad copy the user deleted after it was replaced. If the check stops inside a group, its absent paths are not reported.
5. The third unreadable file stops the check with `DRIVE_FAULTY`. The next check does not read those files again, and so gets further.
6. **[fix 2]** A known bad copy goes to `replaced` once **this check** has read a good copy of its group, before or after it; until then, and if there is none, it is in `damaged`. So a check that stops inside a group never calls it replaced. A good copy that is only in the index does not count. Damage that this check finds is always a problem, even if the group has a good copy; the next check knows it, and can call it replaced.

`replaced` is not a problem: it does not affect `hasProblems` or `allMatch`, and does not cause a `PROBLEMS` line. Without this, no check could end clean after one bad copy, and the advice in section 10 could never be followed.

`checked` counts files that were read or whose size differed, not the known bad ones.

It only proves something if the drive was reconnected after copying, so the app says: "Eject the drive, unplug it and connect it again before checking." It is the only strong proof of the backup.

## 10. Screens

`MainActivity` shows the screen for the current `RunState`. Material 3, light and dark, edge-to-edge insets, all text in `strings.xml`. While Home is visible, check every 2 seconds whether the drive is present, without keeping files open.

**Home** shows the first condition that applies:

| Condition | Content |
|---|---|
| No access, or partial access | Why full access is needed. **Allow access**; if Android no longer asks, **Open settings**. Partial: "You allowed only selected photos. A backup needs all of them." |
| No drive chosen | "Connect your drive, then tap Choose drive. In the next screen open the menu, tap the drive's name, then 'Use this folder'." **Choose drive**. Help: "My drive is not listed" (D7) |
| Drive not connected | "<name> is not connected." **Choose another drive** |
| Backup ID missing or different | "This is not the backup I know. It may have been erased or moved." **Choose drive** |
| Ready | Drive name and free space, folder mode, last result, **Scan**, **Check backup** |

An interrupted run adds **[fix]**: "The last backup stopped before it finished. Do not rely on it yet: the last files may be damaged. Connect the drive and scan again. The app then reads those files again and copies what is missing."

If `problemsSince` is set, Home shows this warning instead of the last result **[fix 2]**: "After the last backup (<time>), the app found copies on the drive that are missing or that it no longer relies on. Do not delete any photos from the phone. Connect the drive, scan and back up again: photos that are still on the phone are copied again. Then eject the drive, unplug it, connect it again and run a whole Check backup."

After a complete run, Home says **[fix 2]**: "Last backup: <time>, complete. New files copied: N. Run Check backup before you delete any photos from the phone." Near the button: "Check backup reads the copies on the drive again. A scan does not. Before checking, eject the drive, unplug it and connect it again."

If the last run was incomplete and the number not backed up is 0, leave that number out **[fix]**.

| State | Content and actions |
|---|---|
| Scanning | What is being compared; **Cancel** (returns to Home) |
| Summary | New (count, size); already backed up; duplicates stored once; free space; per-volume counts; problems; not included (below). **Start backup**, **Back** |
| Copying | Files and bytes done, current name, "Do not unplug the drive." **Cancel**. When stalled: the waiting message, then **Stop waiting** (also in Scanning and Checking) |
| Finished | Headline, counts, problems first, list of copied files, then the eject steps. **Done** |
| Checking / Checked | Progress; then "All N files that were read match" or the advice and the lists of files, with the texts below |
| Failed | Message; **Back** |

**Headlines**
- Complete: "All N photos and videos that Android listed on this phone at <time> are on the drive." Never "everything".
- Disconnected: "The drive disconnected. Backup not complete: N of M files copied. Your photos on the phone are untouched. Check the cable, connect the drive and scan again to continue." No eject steps; add the advice in D14.
- `BACKUP_CHANGED` **[fix]**: "Backup not complete. The backup on the drive changed after the scan. Scan again: photos that are missing from the drive are then copied again."
- Otherwise: "Backup not complete", with the reason and the number not backed up. Never green or a tick.

**Deleting photos [fix 2].** No text may say or suggest that a complete backup or a scan is enough to delete photos from the phone: neither sees damage that leaves the size unchanged. Only a whole Check backup after reconnecting the drive does.
- Below every complete headline, also if nothing was copied: "New files were read back after copying. A backup does not read all older copies again, so damage to them can go unnoticed. Before you delete any photos from the phone, eject the drive, unplug it, connect it again and run a whole Check backup."
- Check, advice above the lists, which can be long (`checkAdvice`):
  1. Stopped, with or without problems: "The rest of the backup was not checked, so there may be damage that nobody has seen yet. A scan does not find such damage. Do not delete any photos from the phone until a whole Check backup has finished without new problems."
  2. Any problems, except after `FINDING_NOT_SAVED`, whose text says to check again first: "Scan and back up again: photos that are still on the phone are copied again. Then eject the drive, unplug it, connect it again and run a whole Check backup."
  3. Finished with problems: "Do not delete any photos from the phone before that check has finished without new problems. A scan alone is not enough, because it does not read every copy. If a file is listed again, keep its photo on the phone."
     Stopped with problems: "If a file is listed again in that check, keep its photo on the phone."
- Clean check: "For everything in the backup's list, this check read a copy that has the content that was copied. This only proves something if the drive was unplugged after the last backup. It says nothing about photos that are not in the backup yet." The headline counts only files that were read, because replaced copies and moved files are not.
- A check that reached the time limit: "Android's time limit for work in the background was reached. Check again and keep the app open." A scan does not continue a check.

**Bad copies [fix 2]** (none of these texts says that a file is certainly damaged: D16)
- Summary and result, titled "Copies the app does not rely on: N": "The app found other contents than it copied, or could not read these files. Some may still be fine. They stay on the drive but are not counted as a backup. Photos that are still on the phone are copied again, unless the drive has another copy that the app counts. If a photo is no longer on the phone, keep the file and try opening it on a computer." This is shown with the complete headline too.
- Check, damaged list, titled "Copies the app does not rely on: N": "This check found other contents or another size than was copied, or an earlier check or scan found the copy damaged or could not read it. Some of these files may still be fine. If a photo is no longer on the phone, keep the file and try opening it on a computer. If you changed a listed file yourself on a computer, give it another name there."
- Check, unreadable list, titled "Could not be read: N": "The app no longer relies on these files, but they may still be fine: a loose cable or a fault of the drive can also be the cause. If a photo is no longer on the phone, keep the file and try opening it on a computer."
- Check, below the lists, if there are any `replaced`: "Old copies that the app no longer relies on: N. For each of them, this check read a good copy elsewhere on the drive. Nothing needs to be done."
- `FINDING_NOT_SAVED`: "The check stopped because its result could not be saved on this phone. Free some storage, then check again before you back up or rely on this backup."
- Copying, once every file is done and the final listing runs: "Checking that the earlier copies are still on the drive..."
- `DRIVE_FAULTY`: "The drive reported errors." (It may now be a single failed listing.)

**Language.** Texts belong in `strings.xml`, except messages about single files and `BackupException` texts, which are English text from `core`. This is a documented limit. **[fix 2]** Messages that ask the user to delete one of the app's own files say that `.media-organiser` is a hidden folder and that Cmd+Shift+. shows hidden files in the Finder. They do not claim that the photos are unaffected, which the app cannot know.

**Always shown with the summary and result:** "Not included: items in the bin (N), photos that are only in the cloud, Secure Folder, and media that apps keep hidden." Add empty and pending files if there are any.

**Unplugging.** Android has no eject call for ordinary apps. After every run where the drive is still connected and responding, including failed ones: "The app has finished with the drive. **Before unplugging**, eject it: swipe down and tap Eject on the USB notification, or use Settings → Storage." Offer a button for `Settings.ACTION_INTERNAL_STORAGE_SETTINGS`. If the drive disappears while Home is open and no run is active: "The drive is no longer connected." The app cannot tell an eject from a dropout, so it must not say the drive was ejected safely.

System back: Summary, Finished, Checked and Failed go Home; during work it leaves the app and the work continues.

## 11. Acceptance criteria

**Dates and names**
- AC-1 `IMG_20240315.jpg`, `20240315_143022.mp4`, `VID-20240315-WA0001.mp4`, `20240315143022.jpg`, `photo_2024-03-15.jpg` and `15-03-2024.jpg` give 2024-03-15.
- AC-2 `99912-03-20245`, `1710500000000`, `20241345`, `0101-01-01` and `20991231` give no filename date; `x_1234-56-78_2024-03-15` gives 2024-03-15.
- AC-3 The source order in section 7 holds, and an invalid EXIF tag falls through to the next.
- AC-4 A file with no valid date is copied to `Undated`.
- AC-5 `SafeName` follows every rule in section 7. Two names differing only in case get different names on the drive.

**Reading the phone**
- AC-6 A JPEG with GPS EXIF and an MP4 with a location box are copied with the same SHA-256 as the file on the phone (device test).
- AC-7 Without `ACCESS_MEDIA_LOCATION`, no file is copied.
- AC-8 With "selected photos" access, or only one of the photo and video permissions, scanning is blocked and explained.
- AC-9 Media in `DCIM`, `Download`, `Pictures`, `Movies` and `Android/media` is found.
- AC-10 Files on the destination volume are never treated as phone media, even when MediaStore indexes that volume.
- AC-11 If one volume cannot be listed, the result is not complete.
- AC-12 After scan, backup, cancel and failure, the phone's media has unchanged paths, hashes and modification times.

**Destination**
- AC-13 Internal storage and other providers are rejected. A memory-card-like volume needs explicit confirmation.
- AC-14 Choosing a drive, its backup folder, or a folder containing the backup reuses the existing backup.
- AC-15 A remembered drive with a missing or different backup ID is not written to.
- AC-16 A read-only drive gives the read-only message before any copying.
- AC-17 If space is insufficient, copying cannot start and both figures are shown.

**Copying**
- AC-18 Every copied file has the same SHA-256 as its source.
- AC-19 If any single storage call fails, or the process stops between any two calls, no incomplete file exists outside `incoming/`, and the next run completes the backup.
- AC-20 No existing file on the drive is ever overwritten, renamed or deleted, except files in `incoming/`.
- AC-21 If the read-back differs, the file is not placed in a date folder and is reported. The third time, the run stops.
- AC-22 A failed `sync` fails the file.
- AC-23 A file of 4 GiB or more on FAT32 is reported as not backed up; the others are copied.
- AC-24 A phone file that changes during copying is reported and not stored.
- AC-25 Removing the drive mid-copy leaves no unfinished file outside `incoming/`. The app, or its next launch, says the backup did not finish.
- AC-26 Cancelling stops within one buffer, keeps finished files, and reports an incomplete backup.

**Later runs**
- AC-27 A second run with no changes copies nothing and reads no phone file contents.
- AC-28 A renamed photo is not copied again. An edited one is copied, and the old copy stays.
- AC-29 Identical phone files are stored once, and every original path is in the index.
- AC-30 With the index deleted, or any line damaged, a run copies nothing that is already present and rebuilds the records.
- AC-31 Files moved within the backup folder are recognised.
- AC-32 A second device ID using the same drive does not duplicate identical files or lose the first phone's records.
- AC-33 A drive listing that wrongly appears empty fails the scan instead of copying everything again.

**App**
- AC-34 No file is copied before the user has seen the summary and tapped **Start backup**.
- AC-35 The complete headline appears only when `isComplete` is true. Test every condition separately.
- AC-36 Rotating or leaving the app does not interrupt or restart work.
- AC-37 After the process is killed mid-run, the next launch shows the interrupted message and starts nothing by itself.
- AC-38 A service timeout ends as incomplete, without a crash.
- AC-39 The merged manifest has only the permissions in section 4, plus any AndroidX adds for its own internal use.
- AC-40 After a run, the app holds no open file on the drive; ejecting does not kill it.
- AC-41 Check backup finds a file whose contents were altered without changing its size.
- AC-42 A run with 10,000 small files finishes without a crash or an "app not responding" dialog. Record the times.

**Disconnects and stalls**
- AC-43 If the drive disappears at any storage call, the run stops with the disconnected headline (if the app survives), never the complete one, and never resumes by itself.
- AC-44 After a disconnect, the next run copies only what is missing. It works even if the last index file is cut short or ends in garbage.
- AC-45 If a file from the last 8 GiB of an unclosed run (6.1) has the right size but wrong contents, the next scan finds it, reports it and copies the original again without deleting the damaged file. (Changed: this said "last 60 seconds".)
- AC-46 If the drive drops out and returns during a run, the run stops and writes nothing more.
- AC-47 A blocked call shows the waiting message after 15 seconds and **Stop waiting** after 60, without an "app not responding" dialog. If the call later returns, nothing more is written.
- AC-48 The third drive I/O error stops the run; phone read errors do not count towards it.

**Bad copies [fix]**
- AC-49 After a check finds a copy damaged with its size unchanged, the next scan copies the original again, also with a new `FindingLog` instance reading the same file (app restart). The bad copy is unchanged on the drive. Every later scan and check lists it; a check lists it as replaced if it has read the new copy (AC-71).
- AC-50 The same holds for a copy the check could not read.
- AC-51 A check is stopped at every storage call in turn, by cancelling, by a disconnect and by a process stop. Each finding made before that is used by the next scan. A disconnect itself never creates a finding, not even if the drive returns at once (`FakeDrive` cannot notice that; test it with a drive whose `isPresent()` stays false after a dropout, as `SafDrive`'s does).
- AC-52 A check makes no change on the drive, whatever it finds.
- AC-53 If a finding cannot be saved, a check stops with `FINDING_NOT_SAVED` and never reports a match; a scan fails. A later scan in the same process still does not count that copy.
- AC-54 After the next completed run, a phone with another device ID and an empty list does not count the bad copy either. If the `D` record is then removed from the drive, the first phone's next run writes it again.
- AC-55 A damaged or unreadable suspect file never gets an `F` record with its actual SHA-256, and later checks list it. An intact suspect file is confirmed, and is not read again by the scan after that run.
- AC-56 An index without `D` records works without conversion and without reading unchanged files.
- AC-57 A scan does not call a file damaged if it was added on a computer, edited there with a different size, or is a damaged copy that was renamed. An added file identical to a photo on the phone is adopted.
- AC-58 With three or more unreadable copies that have an `F` record, repeated scans and checks each get further, and in the end finish.

**Evidence before the headline [fix]**
- AC-59 If a copy that the plan relied on, or one made during the run, is deleted, moved or changes size before the final listing, the result is `BACKUP_CHANGED` and not complete. The next scan repairs it.
- AC-60 If the run files on the drive changed since the scan, Start copies and writes nothing and ends as `BACKUP_CHANGED`.
- AC-61 If the final listing fails, is incomplete, is cancelled or is cut off by a disconnect, the result is not complete.

**Changed photos [fix]**
- AC-62 A photo whose real size or modification time changed while MediaStore's size, time and generation did not is copied again (unit test, and a device test that appends by path without a media scan).
- AC-63 If MediaStore's time differs from the file's for an unchanged photo, it is read once and then recognised without reading. AC-27 holds throughout: asking for size and time is not reading contents.

**Smaller fixes [fix]**
- AC-64 After a scan recognised a moved file, a check reports nothing missing. If no good copy with that content is left, the check does report it.
- AC-65 Which files are suspect does not depend on `copiedAtMillis`: with any clock jump during an unclosed run, a damaged file within the last 8 GiB is found. A run file with an `E` record and a damaged line counts as unclosed.
- AC-66 With the clock set back, a new run file still sorts after all existing ones, and its records are the current ones.
- AC-67 Home shows the new interrupted text. After a check with problems, also one that was cut off after a finding, Home does not call the last backup complete until a new run ends.
- AC-68 `RandomHistoryTest` also includes same-size damage, checks (some cut off) and clock jumps in both directions. A complete result implies that every phone photo has an intact copy, except where the only damage is one that no check or scan has found yet.

**Advice and replaced copies [fix 2]**
- AC-69 After every stopped check, with or without problems, the screen says that the rest was not checked, that a scan does not find such damage, and that no photos should be deleted before a whole check has finished without new problems.
- AC-70 After a finished check with problems, the screen asks for a scan and backup, reconnecting, and another whole check before anything is deleted. No text calls a scan or a complete backup enough.
- AC-71 A known bad copy with a good copy that this check has read, in either order, is in `replaced` only. The check can end with "match", counts only the files it read, and leaves no `PROBLEMS` line.
- AC-72 If that good copy is unreadable, damaged, resized or missing in this check, the known bad copy is in `damaged` and nothing matches.
- AC-73 Damage or a read error that this check finds is a problem, even if it read a good copy with the same content.
- AC-74 A check stopped at any storage call, by cancelling or a disconnect, or abandoned at any progress step, lists a copy as replaced only if it had already read the good one.
- AC-75 A check that is killed after finding only a missing or resized file still leaves the `PROBLEMS` line. For missing files this holds from the end of their group.
- AC-76 No text claims that a copy with a finding is certainly damaged. The texts say to keep the file and try it on a computer if the photo is no longer on the phone.
- AC-77 The messages about an unreadable index file and a damaged ID file say how to show the hidden folder.

## 12. Build steps

Each step compiles, and its tests pass, before the next.

1. **Skeleton changes.** `minSdk` 33, manifest permissions. Check with `./gradlew assembleDebug`.
2. **Core model, dates and names.** Section 5 types, `checkDestination`, `DateResolver`, `SafeName`: AC-1 to AC-5, AC-13.
3. **Fakes and index.** `FakePhone`; `FakeDrive` (in memory, case-insensitive, IDs change on rename and move, names substituted when taken, failure or process stop at any call, altered read-back, false empty listing, a call that blocks until released, disappearing and returning, loss of recently synced data); `BackupIndex`.
4. **Planner.** AC-10, AC-17, AC-23 (planned part), AC-27 to AC-33 (planning part), AC-45.
5. **Copier.** AC-18 to AC-24, AC-26, AC-28 to AC-32, AC-35, AC-43, AC-44, AC-46, AC-48. Test AC-19 by stopping at every storage call in turn.
6. **MediaStorePhone and PhotoAccess**, with instrumented tests: AC-6 to AC-9, AC-11.
7. **SafDrive and DriveChooser**, tested on the virtual disk: AC-14 to AC-16.
8. **Controller, service, journal and screens.** AC-25, AC-34, AC-36 to AC-40, AC-47 (with a fake drive that blocks).
9. **Check backup.** AC-41.
10. **Final check.** `./gradlew :core:test assembleDebug testDebugUnitTest lintDebug`, AC-12 and AC-42 on the emulator, then section 13's phone tests.

Steps 1 to 10 are done. **Fixes:**

11. **Index.** `Finding`, the `D` record, `damaged` and `findings` in `BackupIndex`, the 8 GiB rule, damaged lines. The new `parse` parameter has a default, so nothing else changes. AC-56 (parsing), AC-65.
12. **Findings.** `FindingLog`, `FindingFile`, the rules in 6.2, `plan.findings`, `D` records in `Copier`, the checker rules in section 9, `watchConnection` for scan and check, `FINDING_NOT_SAVED` with its text. AC-49 to AC-58, AC-64. Defects 1, 4 and 5 are fixed here.
13. **Evidence before the headline.** `runFiles`, `relied`, run file names, the final listing, `BACKUP_CHANGED` with its text. AC-59 to AC-61, AC-66. Defect 2.
14. **Changed photos.** `PhoneMedia.stamp`, `MediaStorePhone`, the planner. AC-62, AC-63. Defect 3.
15. **Screens and journal.** The `PROBLEMS` line and all remaining texts in section 10. AC-67. Defect 6.
16. **Test again.** AC-68, the commands of step 10, the tester's reproductions of defects 1 to 4 on the emulator, and AC-42 with times for the stamp pass and the final listing.
17. **Second round (defects A to D of the test report).** `CheckReport.replaced`, `onProblem`, `checkAdvice` and the texts in section 10. AC-69 to AC-77. Done after step 16.

## 13. Testing

### Existing tests that change with the fixes
The four failing tests in `AfterCheckTest` are right as they stand: **no assertion in that file changes.** Only its helper `check()` passes the new `FindingLog`.

| Test | Change |
|---|---|
| `World` | Holds one in-memory `FindingLog`, which survives `connect()`, and passes it to `Planner` and `BackupChecker` |
| `BackupCheckerTest`, `RunControllerTest`, `StallScreenTest` | Pass a `FindingLog` (through `RunEnvironment` in `app`) |
| `PlannerTest`, first AC-45 test | The scan after the repair must list `2023/11/a.jpg` as damaged; it expected an empty list, which is defect 4 |
| `BackupIndexTest`, `last minute of an unclosed run is suspect` | Replace with the 8 GiB rule. The files there are 5 bytes each, so all four become suspect |
| `FindingsTest`, AC-49, AC-50 and AC-55 **[fix 2]** | After the original was copied again, a later check lists the bad copy in `replaced`, no longer in `damaged` |
| `FakePhone` | Add `stamp(item)`, which is not counted in `opened`. By default it returns the size of the bytes and `modifiedSeconds * 1000`, or 0 if that is null. It can be set per file, to imitate an out-of-date MediaStore |
| `PlannerTest`, AC-23 | Its 4 GiB files have 1 byte, so set their stamp to the listed size |


### Emulator (`media_test`, Android 15)
Its configuration mounts no USB drives **[emu]**, but it can create a second volume. These commands were tried and work:
```
adb shell sm set-virtual-disk true
adb shell sm list-disks                       # for example disk:7,336
adb shell sm partition disk:7,336 public      # erases and formats that virtual disk only
adb shell sm list-volumes public              # for example public:7,337 mounted EB7C-1E0C
adb shell sm unmount public:7,337             # eject
adb shell sm mount public:7,337
adb shell sm set-virtual-disk false           # sudden removal; the disk's contents are lost
```
The volume is a 512 MB FAT disk, good for the disk-full, FAT-name, 4 GiB and removal tests. **Repeat steps 7 and 8 on exFAT**, the primary format. This was tried and works:
```
adb root
adb shell sm unmount public:7,337
adb shell mkfs.exfat /dev/block/vold/public:7,337    # erases that virtual disk only
adb shell sm mount public:7,337
```
Run `adb shell sm unmount` at random moments during a copy at least 20 times, mounting and scanning again each time, then compare all hashes (AC-19, AC-44). The emulator cannot produce a real stall, a slow disk or lost disk cache; the fakes cover those.
 Because a second `set-virtual-disk true` creates an empty disk, use `unmount`/`mount` during a copy to test continuing afterwards.

It differs from a USB drive: Android treats it as an **SD card**, so its root cannot be picked (choose a folder such as `Documents`), MediaStore indexes it, and access goes through FUSE.

Use generated media only. Test partial access through the system dialog. For AC-38: `adb shell device_config put activity_manager data_sync_fgs_timeout_duration <ms>`.

### Only the S23+ and the real drive can show
1. The Android and One UI version (Settings → About phone → Software information).
2. Whether the drive appears, its root can be picked, and it is writable: One UI's picker and provider may differ from AOSP.
3. Whether the phone can power the drive. A portable hard disk takes its power from the phone and may need a powered hub. Check that it stays connected for 30 minutes of copying in My Files before testing the app.
4. Whether the drive is recognised after reconnecting and after restarting the phone.
5. Whether a long run survives with the screen off.
6. Real speed, and which WhatsApp folders are found.
7. Unplugging mid-copy.

**First run on the phone:** use an empty drive, or one whose contents are already saved elsewhere, that has **first proved it stays connected** to a computer with a known good cable. A drive that keeps dropping out can test the app but must not hold the only backup. Compare hashes without using the app's code: `adb shell "find /sdcard/DCIM -type f -exec sha256sum {} +"` against `find . -type f -exec shasum -a 256 {} +` in the backup folder on the Mac. Then eject, reconnect and run Check backup. **Do not delete photos from the phone until this has passed, and keep a second backup.**

### Installing on the phone
- **Auto Blocker** (Settings → Security and privacy) blocks apps from outside the stores and commands over USB. It is on by default on phones sold with One UI 6.1.1; upgraded phones keep their earlier setting. Turn it off to install, then on again.
- The drive occupies the USB port, so debug over Wi-Fi: Developer options → Wireless debugging.
- Google is introducing developer verification for sideloaded apps, reported to spread globally in 2027. Google says installing with `adb` remains possible.
- Always sign with the same key. A debug build from another computer cannot update the app.

## 14. Known limits and risks

- One UI may differ from AOSP in the picker, provider and drive formats. This is the largest open risk; do section 13 items 1-4 as soon as step 7 is done, before building the screens.
- **The complete headline can still be wrong** in these cases:
  - A copy was damaged without a change of size, and no check has found it yet. Run Check backup before deleting anything from the phone.
  - A check found damage, but before the next run on this phone the app's data was erased, or another phone used the drive.
  - The phone's list is gone and the `D` record on the drive was lost as well.
  - A finding could not be saved, the user ignored that message, and the app was restarted.
  - A photo was edited keeping its size and modification second, or underneath Android's attribute cache, while MediaStore was out of date (D18).
  - The drive lost data it had reported as saved after the run was closed properly, for example when unplugged without ejecting. Check backup finds this.
- **A copy the app no longer relies on may be intact** (D16). If reads fail while the drive stays mounted, intact copies are listed for good. They are copied again if the photo is still on the phone. If it is not, every check goes on listing the only copy as a problem, and the user has to try it on a computer.
- After a whole check, Home does not remember that it was clean. A check that was stopped without finding anything leaves no trace on Home either; the text about deleting photos is always there.
- A file that was moved on the drive and is no longer on the phone cannot be recognised by a scan, so checks go on listing it as missing or moved. A deleted backup of a photo that is no longer on the phone is listed too, which is correct.
- Three unreadable files **without** a record, of the same size as new photos, stop every scan with a drive error. Move them out of the backup folder on a computer.
- A photo that MediaStore still lists but that no longer exists keeps the backup incomplete until Android updates its list.
- More than 51 different files with the same name in one folder cannot all be stored. They are reported and the backup stays incomplete. A finer folder mode avoids this.
- A hard disk can lose recently written data if pulled out, even after `fsync`. Ejecting matters.
- exFAT and FAT32 have no journal. A disconnect can damage the filesystem, including files copied long before, or stop the phone mounting it. The app limits the harm but cannot prevent it. If this happens, repair the drive on a computer and run Check backup.
- A failing drive makes a poor backup whatever the software does. Check its health on a computer if it disconnects again with a good cable.
- Large exFAT drives can use large allocation blocks, so many small files may take more space than their size. The space check rounds up to the drive's own block size.
- Copies show the backup date as their file date (D11).
- Picking a folder **inside** an existing backup, such as `2024`, creates a second backup there. The chosen location is shown on Home.
- Some cameras put UTC time in filenames, so files from near midnight may land a day out. `DD-MM-YYYY` is assumed for ambiguous names, as in Python.
- Very large single folders can hit FAT32's per-folder limit; this is most likely in year mode. Such files are reported as failed.

## 15. References

- MediaStore, location data: https://developer.android.com/training/data-storage/shared/media
- Partial photo access: https://developer.android.com/about/versions/14/changes/partial-photo-video-access
- Folder picker: https://developer.android.com/training/data-storage/shared/documents-files
- Video conversion: https://developer.android.com/media/platform/transcoding
- Foreground service timeouts: https://developer.android.com/develop/background-work/services/fgs/timeout
- Wireless debugging: https://developer.android.com/studio/run/device
- Samsung app management: https://developer.samsung.com/mobile/app-management.html
- Samsung Auto Blocker: https://www.samsung.com/us/support/answer/ANS10003636
- Samsung USB drive formats (Russian): https://www.samsung.com/ru/support/mobile-devices/what-to-do-if-the-samsung-galaxy-does-not-detect-the-usb-flash-drive-when-connected-via-usb-otg/
- Developer verification: https://support.google.com/android-developer-console/answer/16561738
- S23+ USB speed (review): https://www.notebookcheck.net/Samsung-Galaxy-S23-smartphone-review-The-better-Galaxy-S23.700333.0.html
- AOSP, tag `android-15.0.0_r1`: `frameworks/base` (`ExternalStorageProvider.java`, `FileSystemProvider.java`, `FileUtils.java`, `StorageManagerService.java`), `system/vold` (`PublicVolume.cpp`, `Disk.cpp`, `Process.cpp`), `packages/providers/MediaProvider` (`MediaProvider.java`, `RedactionUtils.java`, `TranscodeHelperImpl.java`)
