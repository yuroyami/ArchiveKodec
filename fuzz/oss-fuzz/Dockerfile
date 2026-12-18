# OSS-Fuzz build image for projects/archivekodec.
FROM gcr.io/oss-fuzz-base/base-builder-jvm
RUN git clone --depth 1 https://github.com/yuroyami/ArchiveKodec archivekodec
WORKDIR archivekodec
COPY build.sh $SRC/
