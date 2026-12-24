#!/usr/bin/env bash
# All tests, about 25 minutes. None of them talks to a real TV.  ./tests/run.sh [quick]   (quick: 2 minutes)
cd "$(dirname "$0")" || exit 1
fail=0
run() { echo; echo "=== $*"; "$@" || fail=1; }
CP=$(python3 -c "import rig; print(rig.classpath())") || exit 1
run java -cp "$CP" app.tvremote.core.TyperTest
run java -cp "$CP" app.tvremote.core.UpdatesTest
run python3 test_typer.py
run python3 test_updates_page.py
[ "${1:-}" = quick ] && exit $fail
run python3 test_states.py
run python3 test_looks.py
run python3 test_typing_page.py java
run python3 test_typing_page.py python
run python3 test_pairing.py java
run python3 test_pairing.py python
run python3 test_reliability.py
echo; [ $fail = 0 ] && echo "EVERYTHING PASSED" || echo "SOMETHING FAILED"
exit $fail
