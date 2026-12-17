cmake_minimum_required(VERSION 3.11)
project(KVSWebRTCCanary LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 11)

include(FetchContent)

option(CANARY_USE_OPENSSL "OPenssl" ON)
option(CANARY_USE_MBEDTLS "MBedtls" OFF)

# WebRTC C SDK ref (branch, tag or SHA). The release track uses main. The develop track passes
# -DKVS_WEBRTC_C_REF=develop, or a feature branch. scripts/build-storage-master.sh reads this default.
set(KVS_WEBRTC_C_REF "main" CACHE STRING "amazon-kinesis-video-streams-webrtc-sdk-c ref to build")
message(STATUS "KVS WebRTC C SDK ref: ${KVS_WEBRTC_C_REF}")

FetchContent_Declare(
  webrtc
  GIT_REPOSITORY https://github.com/awslabs/amazon-kinesis-video-streams-webrtc-sdk-c
  GIT_TAG        ${KVS_WEBRTC_C_REF}
)

FetchContent_Declare(
  cloudwatch
  GIT_REPOSITORY https://github.com/aws/aws-sdk-cpp
  GIT_TAG        1.11.217
)

# The AWS SDK for C++ below only sends the canary's metrics and logs. Every part of it must use the same
# crypto library, the system OpenSSL, whatever crypto library webrtc-c is built with. webrtc-c's configure
# prepends its dependency folder to PKG_CONFIG_PATH, so remember the caller's value before it runs.
set(CANARY_PKG_CONFIG_PATH_BEFORE_WEBRTC "$ENV{PKG_CONFIG_PATH}")
# FindOpenSSL and pkg-config cache entries. webrtc-c's lookups leave them behind for later find_package() calls.
set(CANARY_OPENSSL_CACHE_REGEX "^(OPENSSL_|_OPENSSL_|__pkg_config_checked__OPENSSL$|pkgcfg_lib__OPENSSL_)")

FetchContent_GetProperties(webrtc)
if(NOT webrtc_POPULATED)
  FetchContent_Populate(webrtc)
  set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
  if(CANARY_USE_OPENSSL)
    message(STATUS "Setting USE_OPENSSL to ON for webrtc")
    set(USE_OPENSSL ON CACHE BOOL "Openssl" FORCE)
  elseif(CANARY_USE_MBEDTLS)
    message(STATUS "Setting USE_OPENSSL to OFF and USE_MBEDTLS to ON for webrtc")
    set(USE_OPENSSL OFF CACHE BOOL "Openssl" FORCE)
    set(USE_MBEDTLS ON CACHE BOOL "Openssl" FORCE)
  endif()
  set(BUILD_SAMPLE OFF)
  add_subdirectory(${webrtc_SOURCE_DIR} ${webrtc_BINARY_DIR} EXCLUDE_FROM_ALL)
endif()

# Print the crypto library webrtc-c resolved to, whatever extra cmake arguments the run passed.
if(USE_AWS_LC AND USE_AWS_LC_FIPS)
  set(CANARY_WEBRTC_CRYPTO "AWS-LC FIPS, ${AWSLC_CRYPTO_LIBRARY}")
elseif(USE_AWS_LC)
  set(CANARY_WEBRTC_CRYPTO "AWS-LC, ${AWSLC_CRYPTO_LIBRARY}")
elseif(CANARY_USE_MBEDTLS)
  set(CANARY_WEBRTC_CRYPTO "mbedTLS")
else()
  set(CANARY_WEBRTC_CRYPTO "OpenSSL, ${OPENSSL_CRYPTO_LIBRARY}")
endif()
message(STATUS "Canary crypto: webrtc-c uses ${CANARY_WEBRTC_CRYPTO}")

# Give the AWS SDK a clean OpenSSL lookup. Without it, aws-c-cal (the SDK's crypto layer) finds webrtc-c's crypto
# library while the SDK core and s2n find the system OpenSSL, and the canary crashes in Aws::InitAPI. webrtc-c's
# cache entries are saved here and put back after the SDK is configured, so that a re-run of cmake gives webrtc-c
# the same results as the first run.
function(canary_clear_openssl_cache)
  get_cmake_property(cache_vars CACHE_VARIABLES)
  foreach(var IN LISTS cache_vars)
    if(var MATCHES "${CANARY_OPENSSL_CACHE_REGEX}")
      unset(${var} CACHE)
    endif()
  endforeach()
endfunction()

get_cmake_property(CANARY_CACHE_VARIABLES CACHE_VARIABLES)
set(CANARY_SAVED_OPENSSL_CACHE "")
foreach(CANARY_VAR IN LISTS CANARY_CACHE_VARIABLES)
  if(CANARY_VAR MATCHES "${CANARY_OPENSSL_CACHE_REGEX}")
    get_property(CANARY_SAVED_${CANARY_VAR}_TYPE CACHE ${CANARY_VAR} PROPERTY TYPE)
    get_property(CANARY_SAVED_${CANARY_VAR}_VALUE CACHE ${CANARY_VAR} PROPERTY VALUE)
    if(CANARY_SAVED_${CANARY_VAR}_TYPE STREQUAL "" OR CANARY_SAVED_${CANARY_VAR}_TYPE STREQUAL "UNINITIALIZED")
      set(CANARY_SAVED_${CANARY_VAR}_TYPE STRING)
    endif()
    list(APPEND CANARY_SAVED_OPENSSL_CACHE ${CANARY_VAR})
  endif()
endforeach()
canary_clear_openssl_cache()
if(CANARY_PKG_CONFIG_PATH_BEFORE_WEBRTC STREQUAL "")
  unset(ENV{PKG_CONFIG_PATH})
else()
  set(ENV{PKG_CONFIG_PATH} "${CANARY_PKG_CONFIG_PATH_BEFORE_WEBRTC}")
endif()

FetchContent_GetProperties(cloudwatch)
if(NOT cloudwatch_POPULATED)
  FetchContent_Populate(cloudwatch)
  # AWS SDK options
  set(CUSTOM_MEMORY_MANAGEMENT OFF)
  set(ENABLE_TESTING OFF)
  set(BUILD_ONLY "monitoring;logs")
  set(USE_OPENSSL ON)
  set(CMAKE_CXX_FLAGS "-Wno-error=deprecated-declarations")
  add_subdirectory(${cloudwatch_SOURCE_DIR} ${cloudwatch_BINARY_DIR} EXCLUDE_FROM_ALL)
endif()

# Stop if the parts of the AWS SDK still found different crypto libraries. aws-c-cal records its lookup in the
# FindOpenSSL cache entries. The SDK core and s2n record theirs in the crypto_* entries.
if(crypto_SHARED_LIBRARY)
  set(CANARY_SDK_CRYPTO_LIBRARY "${crypto_SHARED_LIBRARY}")
else()
  set(CANARY_SDK_CRYPTO_LIBRARY "${crypto_STATIC_LIBRARY}")
endif()
message(STATUS "Canary crypto: AWS SDK aws-c-cal uses ${OPENSSL_INCLUDE_DIR}, ${OPENSSL_CRYPTO_LIBRARY}")
message(STATUS "Canary crypto: AWS SDK core and s2n use ${crypto_INCLUDE_DIR}, ${CANARY_SDK_CRYPTO_LIBRARY}")
if(OPENSSL_INCLUDE_DIR AND OPENSSL_CRYPTO_LIBRARY AND crypto_INCLUDE_DIR AND CANARY_SDK_CRYPTO_LIBRARY)
  get_filename_component(CANARY_CAL_INCLUDE "${OPENSSL_INCLUDE_DIR}" REALPATH)
  get_filename_component(CANARY_SDK_INCLUDE "${crypto_INCLUDE_DIR}" REALPATH)
  get_filename_component(CANARY_CAL_LIB_DIR "${OPENSSL_CRYPTO_LIBRARY}" DIRECTORY)
  get_filename_component(CANARY_SDK_LIB_DIR "${CANARY_SDK_CRYPTO_LIBRARY}" DIRECTORY)
  get_filename_component(CANARY_CAL_LIB_DIR "${CANARY_CAL_LIB_DIR}" REALPATH)
  get_filename_component(CANARY_SDK_LIB_DIR "${CANARY_SDK_LIB_DIR}" REALPATH)
  if(NOT CANARY_CAL_INCLUDE STREQUAL CANARY_SDK_INCLUDE OR NOT CANARY_CAL_LIB_DIR STREQUAL CANARY_SDK_LIB_DIR)
    message(FATAL_ERROR
      "The AWS SDK for C++ found two crypto libraries. aws-c-cal uses ${OPENSSL_INCLUDE_DIR} and "
      "${OPENSSL_CRYPTO_LIBRARY}. The SDK core and s2n use ${crypto_INCLUDE_DIR} and "
      "${CANARY_SDK_CRYPTO_LIBRARY}. The canary would crash in Aws::InitAPI. Check what sets OpenSSL paths "
      "or PKG_CONFIG_PATH before add_subdirectory(cloudwatch).")
  endif()
endif()

canary_clear_openssl_cache()
foreach(CANARY_VAR IN LISTS CANARY_SAVED_OPENSSL_CACHE)
  set(${CANARY_VAR} "${CANARY_SAVED_${CANARY_VAR}_VALUE}" CACHE ${CANARY_SAVED_${CANARY_VAR}_TYPE} "" FORCE)
endforeach()

# pass ca cert location to sdk
add_definitions(-DKVS_CA_CERT_PATH="${CMAKE_SOURCE_DIR}/certs/cert.pem")
add_definitions(-DCMAKE_DETECTED_CACERT_PATH)

include_directories(${cloudwatch_SOURCE_DIR}/aws-cpp-sdk-core/include)
include_directories(${cloudwatch_SOURCE_DIR}/aws-cpp-sdk-monitoring/include)
include_directories(${cloudwatch_SOURCE_DIR}/aws-cpp-sdk-logs/include)
include_directories(${webrtc_SOURCE_DIR}/src/include)
include_directories(${webrtc_SOURCE_DIR}/open-source/include)
link_directories(${webrtc_SOURCE_DIR}/open-source/lib)
add_library(
  kvsWebrtcCanary
  src/Config.cpp
  src/CloudwatchLogs.cpp
  src/CloudwatchMonitoring.cpp
  src/Cloudwatch.cpp
  src/Peer.cpp
  src/media-server-storage/Common.cpp)
target_link_libraries(
  kvsWebrtcCanary
  PUBLIC
  kvsWebrtcClient
  kvsWebrtcSignalingClient
  kvspicUtils
  aws-cpp-sdk-core
  aws-cpp-sdk-monitoring
  aws-cpp-sdk-logs)

add_executable(
  kvsWebrtcCanaryWebrtc
  src/CanaryWebrtc.cpp)
target_link_libraries(
  kvsWebrtcCanaryWebrtc
  kvsWebrtcCanary)

add_executable(
  kvsWebrtcCanarySignaling
  src/CanarySignaling.cpp)
target_link_libraries(
  kvsWebrtcCanarySignaling
  kvsWebrtcCanary)

add_executable(
  kvsWebrtcStorageSample
  src/media-server-storage/kvsWebRTCClientMaster.cpp)
target_link_libraries(
  kvsWebrtcStorageSample
  kvsWebrtcCanary)

file(COPY "${CMAKE_CURRENT_SOURCE_DIR}/assets" DESTINATION .)
