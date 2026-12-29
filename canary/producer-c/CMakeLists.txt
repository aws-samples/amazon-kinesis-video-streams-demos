cmake_minimum_required(VERSION 3.11)

project(KinesisVideoProducerCloudwatch LANGUAGES C CXX)
include(FetchContent)

set(CMAKE_CXX_STANDARD 11)

# AWS SDK options
set(CUSTOM_MEMORY_MANAGEMENT OFF CACHE BOOL "Tell AWS SDK to not use custom memory management" FORCE)
set(ENABLE_TESTING OFF CACHE BOOL "Disable building tests for AWS SDK" FORCE)
set(BUILD_ONLY "monitoring;logs" CACHE STRING "Tell AWS SDK to only build monitoring and logs" FORCE)
set(BUILD_COMMON_CURL ON CACHE BOOL "Curl" FORCE)
if(USE_AWS_LC)
  # -DUSE_AWS_LC=ON builds the canary on Producer C's AWS-LC backend. It needs a Producer C ref that has the
  # backend. The system OpenSSL and libcurl cannot serve it, so Producer C builds AWS-LC and a libcurl linked
  # against it into ${producerc_SOURCE_DIR}/open-source.
  set(BUILD_DEPENDENCIES ON CACHE BOOL "Deps in kvs" FORCE)
  # Producer C allows one crypto backend, so its USE_OPENSSL must be off. A plain variable, not a cache entry:
  # the AWS SDK has an option of the same name and needs the opposite value below. CMP0077 lets Producer C's
  # option() keep the plain variable.
  set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
  set(USE_OPENSSL OFF)
else()
  set(BUILD_DEPENDENCIES OFF CACHE BOOL "Deps in kvs" FORCE)
endif()

# -DKVS_SDK_TRACK=develop builds PIC and Producer C from their develop branches. See ../cmake/KvsSdkSource.cmake.
include(${CMAKE_CURRENT_SOURCE_DIR}/../cmake/KvsSdkSource.cmake)
kvs_sdk_top_level_ref(${KVS_PRODUCER_C_REF} PRODUCER_C_GIT_TAG)
kvs_sdk_prepare_layers(PIC)

FetchContent_Declare(
        producerc
        GIT_REPOSITORY https://github.com/awslabs/amazon-kinesis-video-streams-producer-c.git
        GIT_TAG        ${PRODUCER_C_GIT_TAG}
)

FetchContent_Declare(
        cloudwatch
        GIT_REPOSITORY https://github.com/aws/aws-sdk-cpp
        GIT_TAG        1.11.92
)

FetchContent_GetProperties(producerc)
if(NOT producerc_POPULATED)
  FetchContent_Populate(producerc)
  add_subdirectory(${producerc_SOURCE_DIR} ${producerc_BINARY_DIR} EXCLUDE_FROM_ALL)
endif()
kvs_sdk_verify_layers()

FetchContent_GetProperties(cloudwatch)
if(NOT cloudwatch_POPULATED)
  FetchContent_Populate(cloudwatch)
  set(CMAKE_CXX_FLAGS "-Wno-error=deprecated-declarations")
  if(USE_AWS_LC)
    # One TLS stack per process: the AWS SDK uses the AWS-LC and libcurl that Producer C installed, not the
    # system OpenSSL and libcurl. For the AWS SDK, USE_OPENSSL=ON means "use the libcrypto found on the prefix
    # path" instead of building its bundled copy.
    set(USE_OPENSSL ON)
    set(CMAKE_PREFIX_PATH ${producerc_SOURCE_DIR}/open-source ${CMAKE_PREFIX_PATH})
    # The libcrypto Producer C found and checked to be AWS-LC. Without this the AWS SDK prefers a static
    # libcrypto.a, which only the system OpenSSL provides.
    set(crypto_LIBRARY ${OPENSSL_CRYPTO_LIBRARY})
    # Find libcurl as a library file, as on the system libcurl path. This AWS SDK version cannot configure
    # against the CURL::libcurl target that curl's own CMake package provides.
    set(CURL_NO_CURL_CMAKE ON)
  endif()
  add_subdirectory(${cloudwatch_SOURCE_DIR} ${cloudwatch_BINARY_DIR} EXCLUDE_FROM_ALL)
endif()

file(GLOB PIC_HEADERS "${pic_project_SOURCE_DIR}/src/*/include")
include_directories(${cloudwatch_SOURCE_DIR}/aws-cpp-sdk-core/include)
include_directories(${cloudwatch_SOURCE_DIR}/aws-cpp-sdk-monitoring/include)
include_directories(${cloudwatch_SOURCE_DIR}/aws-cpp-sdk-logs/include)
include_directories(${producerc_SOURCE_DIR}/src/include)
include_directories(${producerc_SOURCE_DIR}/open-source/include)
include_directories("${PIC_HEADERS}")

link_directories(${producerc_SOURCE_DIR}/open-source/lib)
add_executable(
        kvsProducerSampleCloudwatch
        canary/KvsProducerSampleCloudwatch.cpp
        canary/CanaryStreamUtils.cpp
        canary/CanaryLogsUtils.cpp
        canary/CanaryUtils.h)
target_link_libraries(
        kvsProducerSampleCloudwatch
        cproducer
        kvspicUtils
        aws-cpp-sdk-core
        aws-cpp-sdk-monitoring
        aws-cpp-sdk-logs)

