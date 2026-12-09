#!/bin/sh
tag="$(git describe --tags --abbrev=0 --match 'an-*' 2>/dev/null)"
if [ -z "${tag}" ]; then
  echo "no-tag+$(git rev-parse --short HEAD)"
  exit 0
fi
commits="$(git rev-list ${tag}..HEAD --count)"
if [ "${commits}" = "0" ]; then
  echo "${tag}"
else
  echo "${tag}.${commits}+$(git rev-parse --short HEAD)"
fi