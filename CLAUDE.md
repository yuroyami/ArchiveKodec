# Notes for AI coding sessions

Read CONTRIBUTING.md before changing tests, and above all its section "Symbolic links in tests".
Never clean up a directory holding symbolic links with `File.deleteRecursively()` or `rm -rf`, and
never create a link to `/` or to a real directory outside the test's temporary directory. A test
that did both deleted the whole file system of two containers.
