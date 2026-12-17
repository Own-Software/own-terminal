"""waitlog.py PATTERN [TIMEOUT]: print the first NEW CardReader log line matching PATTERN, then exit at once.
Exits with "timed out" after TIMEOUT seconds even if the log is quiet."""
import re, subprocess, sys, threading
since = subprocess.run(["adb", "shell", "date '+%m-%d %H:%M:%S.000'"], capture_output=True, text=True).stdout.strip()
p = subprocess.Popen(["adb", "logcat", "-T", since, "-v", "time", "-s", "CardReader:*"], stdout=subprocess.PIPE, text=True)
timer = threading.Timer(float(sys.argv[2] if len(sys.argv) > 2 else 120), p.kill)
timer.start()
try:
    for line in p.stdout:
        if re.search(sys.argv[1], line):
            print(line.rstrip(), flush=True)
            sys.exit(0)
    sys.exit("timed out")
finally:
    timer.cancel()
    p.kill()
