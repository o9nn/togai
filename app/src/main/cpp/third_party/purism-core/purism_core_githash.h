/* Fixed replacement for the header PurismCore's own CMake generates with cmake/GitHash.cmake
   (force-included into src/core.c, read by csmGetExtendedVersionString). The vendored copy came
   from a source archive without git metadata, so the revision is recorded as such. */
#define PSM_GIT_HASH "togai-vendored-1.1.0"
