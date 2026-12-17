# Mbed TLS development Environment on docker

Docker files for some of the supported platforms are provided here. These are prepared with all necessary tools for building and testing Mbed TLS library and its sample applications (as tested in the CI). These images can also be seen as a reference for building a development environment for Mbed TLS.

These images have proved very useful in replicating CI build environment and reproducing build & test failures. Hence, very useful for developers fixing issues found in the CI.

## Using the images


Remember to build the docker image before running `run.sh`.

## Getting pre-built images from the CI

See the [Quick Start section of the top-level README](../../README.md#quick-start) in this repository.

## Re-building images locally

A docker image can be built with following command:
```sh
cd mbedtls-test/resources/docker_files
sudo docker build --network=host -t ubuntu-18.04 -f ubuntu-18.04/Dockerfile .
```
This creates an image from the specified file. The built image is maintained by docker in its own workspace on the host. Don't worry where the built image is gone! From this point the built image is referred by its tag name. For example `ubuntu-18.04`. See [Listing images](#listing-images) below.

Note: `--network=host` may or may not be necessary depending on your machine's
configuration, including whether you're using a VPN or not.

## Running the images using the helper script

The helper script `run.sh` can be used to launch a docker image:
```sh
./run.sh <mount dir> <image tag>
```
`run.sh` makes it easier to start images with a suitable working environment. It:
- mounts a local directory on to the container at startup. Hence, a local checkout of Mbed TLS can be used and artefacts produced can be preserved even after exiting the image.
- configures user ids for the docker user to be same as the host user to preserve the permissions on the files created or modified inside the docker.

## Running Coverity locally

`run_coverity.sh` captures a build in Docker; add `--upload` to submit it.
Requires a checkout with submodules, our Ubuntu 24.04 image, and `COVERITY_TOKEN`.
It runs `scripts/min_requirements.py`, then installs `requests` in a temporary venv.

Pass the checkout directory and image tag (`ubuntu-24.04` below).
`--email` overrides `mbed-tls-security@lists.trustedfirmware.org`.
Output remains in the checkout after the container exits:

- `cov-int/`: raw capture, including `cov-int/build-log.txt`.
- `coverity-results/mbedtls-YY-MM-DD.tar.gz`: archive saved after a successful run,
  with or without upload.

Progress is printed to the terminal.

```sh
export COVERITY_TOKEN=...

# Automatic capture, without uploading
resources/docker_files/run_coverity.sh /path/to/mbedtls ubuntu-24.04

# Interactive shell; prints the capture command to run manually
resources/docker_files/run_coverity.sh --interactive /path/to/mbedtls ubuntu-24.04

# Capture and upload
resources/docker_files/run_coverity.sh --upload /path/to/mbedtls ubuntu-24.04
```

## Running the images manually

The following basic command starts docker in an interactive mode:
```sh
sudo docker run --network=host --rm -i -t ubuntu-18.04
```
Above, `-i` is for interactive mode and `-t` is for emulating a tty. `--rm` tells docker to cleanup the container after exit. (See note above regarding `--network=host`.) All images launch `bash` on startup. Hence, user is on a `bash` shell when image is started in the interactive mode.

## Listing images

Built images on host machine can be viewed using the command:
```sh
sudo docker images
```
