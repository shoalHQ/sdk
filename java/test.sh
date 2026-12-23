#!/bin/sh
# Compiles the SDK and its tests with the JDK alone and runs them.
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir out
javac -d out $(find src -name "*.java")
java -cp out com.useshoal.ShoalTest
