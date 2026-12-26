# BEFORE_COMMIT

Everything pushed is public and can't be taken back: also old commits, commit messages and test files. Go through this
before every commit, and the last part before every push and release.

`python3 tools/release/private_check.py install` puts the automatic check into git's hooks (commit, commit message,
push). It stops on a find. Never go round it (`--no-verify`): fix the find, or – if the text is right to publish – add
an `allow:` line to the private list and say so to the owner.

The private list, `~/.klipp/private-patterns.txt`, is on the owner's machine only. Names, numbers and companies are
written there, never here.

## Before every commit

- [ ] **Paths and addresses.** No home folders, folder names from this machine, local network addresses or ports to a
      phone. Scripts use `$HOME`, `$(pwd)` or a parameter.
- [ ] **Nothing private.** No e-mail address, phone number, real name, project name or file name of the owner's or of
      anyone who sent a file, in code, texts or test files. People who contribute on GitHub are named there by their
      public account only. Names and e-mail addresses that say who made a commit (author, `Co-authored-by`) are fine.
- [ ] **No device identities.** No serial numbers, adb names, advertising ids. A phone is its model.
- [ ] **No companies or programs of others** as a model, in code, texts, tests, comments, file names or commit messages.
      Allowed: what is needed to say what a file is (a camera's log, a codec), and licences.
- [ ] **No keys or passwords.** No signing key, `keystore.properties`, `local.properties`, token or `.env`.
- [ ] **Pictures, sound, films and projects.** Only generated or freely licensed test material, with its source and
      licence. No people from private recordings, no screenshots of private projects, no place or device details in the
      metadata (EXIF, QuickTime).
- [ ] **Logs and reports.** No crash logs, traces, exported project files or internal working notes.
- [ ] **Read the whole diff**, new files included (`git status`, `git diff --cached`), and the commit message.
- [ ] **Licences.** New third-party code or data is in the inventory with its licence and source.

## Before every push and release

- [ ] **Every commit not yet pushed**, not only the last one: `python3 tools/release/private_check.py range origin/<branch>..HEAD`.
      A thing removed in a later commit is still in the earlier one.
- [ ] **The finished files:** `python3 tools/release/private_check.py files <APK>` and
      `… sources <source archive> …`. Compilers put the
      folder they ran in into libraries: a new native library is built with `-ffile-prefix-map`.
- [ ] `tools/release/verify.sh` went through to `== verified`. A find is fixed, never skipped.
- [ ] **Texts that go out** – release notes, replies, web pages, store texts – have been through the same list and been
      read by the owner.
- [ ] The owner has said yes to exactly this push or release.
