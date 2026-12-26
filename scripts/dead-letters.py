#!/usr/bin/env python3
"""Shows the events that services could not handle, and gives them to those services again.

    scripts/dead-letters.py                    what is waiting
    scripts/dead-letters.py replay  catalog    try again, after fixing the cause
    scripts/dead-letters.py discard catalog    stop showing them. They stay in Kafka

Without a service name, replay covers all of them. Events that still fail come back to the list.
"""
import json
import os
import subprocess
import sys
import time

SERVICES = ["catalog", "inventory", "checkout", "notifications"]


def call(service, method, path):
    # The edge does not let these calls through, and the Java image has no curl, so send them over a plain socket.
    script = (f"exec 3<>/dev/tcp/127.0.0.1/8080; printf '{method} /actuator/deadletters{path} HTTP/1.0\\r\\n"
              "Host: localhost\\r\\nContent-Length: 0\\r\\n\\r\\n' >&3; cat <&3")
    command = ["docker", "compose", "exec", "-T", service, "bash", "-c", script]
    result = subprocess.run(command, capture_output=True, text=True)
    # Reading the output as text turns the line breaks of HTTP into plain ones.
    head, _, body = result.stdout.partition("\n\n")
    if " 200" not in head.split("\n")[0]:
        sys.exit(f"{service} did not answer: {result.stderr or result.stdout}")
    return json.loads(body)


def show(services):
    for service in services:
        answer = call(service, "GET", "")
        print(f"{service}: {answer['waiting']} waiting")
        for event in answer["events"]:
            tries = f", replayed {event['replays']} times" if event["replays"] else ""
            print(f"  {event['failed_at'][:19]}Z from {event['origin']}, key {event['key']}{tries}")
            print(f"    error: {event['error']}")
            print(f"    event: {event['event']}")


def main():
    action, services = (sys.argv[1] if len(sys.argv) > 1 else "list"), sys.argv[2:]
    if action not in ("list", "replay", "discard") or set(services) - set(SERVICES):
        sys.exit(__doc__)
    if action == "discard" and not services:
        sys.exit("Say whose events to discard: " + ", ".join(SERVICES))
    os.chdir(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
    if action != "list":
        for service in services or SERVICES:
            print(f"{service}: {call(service, 'POST', '/' + action)}")
        time.sleep(5)  # Enough for the tries that an event gets before it is set aside again.
        print("\nStill waiting:")
    show(services or SERVICES)


if __name__ == "__main__":
    main()
