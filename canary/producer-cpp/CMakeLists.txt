cmake_minimum_required(VERSION 3.15)

include(FetchContent)
project(KinesisVideoProducerCloudwatch)

set(CMAKE_CXX_STANDARD 17)

# -DKVS_SDK_TRACK=develop builds PIC, Producer C and Producer CPP from their develop branches. See ../cmake/KvsSdkSource.cmake.
include(${CMAKE_CURRENT_SOURCE_DIR}/../cmake/KvsSdkSource.cmake)
kvs_sdk_top_level_ref(${KVS_PRODUCER_CPP_REF} PRODUCER_CPP_GIT_TAG)
kvs_sdk_prepare_layers(PIC PRODUCER_C)

FetchContent_Declare(
        producercpp
        GIT_REPOSITORY https://github.com/awslabs/amazon-kinesis-video-streams-producer-sdk-cpp.git
        GIT_TAG        ${PRODUCER_CPP_GIT_TAG}
)

FetchContent_Declare(
        cloudwatch
        GIT_REPOSITORY https://github.com/aws/aws-sdk-cpp
        # 1.11.248 or later is needed: older versions fail the CURL_HAS_H2 configure check when curl is the
        # CURL::libcurl alias target that curl 8.x installs (Producer C 1.6.5 and later build curl 8.17).
        GIT_TAG        1.11.921
)

FetchContent_GetProperties(producercpp)
if(NOT producercpp_POPULATED)
  FetchContent_Populate(producercpp)
  set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
  if(USE_AWS_LC)
    # -DUSE_AWS_LC=ON builds the canary on Producer C's AWS-LC backend. It needs a Producer C ref that has the
    # backend. Producer C allows one crypto backend, so its USE_OPENSSL is off.
    set(USE_OPENSSL OFF)
    # The dependencies install into the build dir, not next to the sources: a workspace that built OpenSSL
    # before keeps lib/ and include/, and Producer C skips building AWS-LC when the prefix already has a libssl.
    set(OPEN_SRC_INSTALL_PREFIX ${CMAKE_CURRENT_BINARY_DIR}/open-source)
    # The SDKs add the prefix to these two only when they choose the prefix themselves. automake's configure
    # needs the autoconf just built into bin/. Producer C looks libcurl up with pkg-config and stops unless it
    # is the one built against AWS-LC.
    set(ENV{PATH} "${OPEN_SRC_INSTALL_PREFIX}/bin:$ENV{PATH}")
    set(ENV{PKG_CONFIG_PATH} "${OPEN_SRC_INSTALL_PREFIX}/lib/pkgconfig:$ENV{PKG_CONFIG_PATH}")
  else()
    set(USE_OPENSSL ON)
    set(OPEN_SRC_INSTALL_PREFIX ${CMAKE_CURRENT_SOURCE_DIR})
  endif()
  add_subdirectory(${producercpp_SOURCE_DIR} ${producercpp_BINARY_DIR} EXCLUDE_FROM_ALL)
endif()
kvs_sdk_verify_layers()

FetchContent_GetProperties(cloudwatch)
if(NOT cloudwatch_POPULATED)
  FetchContent_Populate(cloudwatch)
  set(CUSTOM_MEMORY_MANAGEMENT OFF)
  set(ENABLE_TESTING OFF)
  # Must be a cache entry: aws-sdk-cpp declares BUILD_ONLY with set(... CACHE ...), which on a fresh configure
  # drops a plain variable of the same name, so every service would be built. Same as canary/producer-c.
  set(BUILD_ONLY "monitoring;logs" CACHE STRING "Tell AWS SDK to only build monitoring and logs" FORCE)
  if(USE_AWS_LC)
    # One TLS stack per process: the AWS SDK uses the AWS-LC and libcurl that the Producer SDK installed. For
    # the AWS SDK, USE_OPENSSL=ON means "use the libcrypto found on the prefix path" instead of building its
    # bundled copy.
    set(USE_OPENSSL ON)
    set(CMAKE_PREFIX_PATH ${OPEN_SRC_INSTALL_PREFIX})
    set(crypto_INCLUDE_DIR ${OPEN_SRC_INSTALL_PREFIX}/include CACHE PATH "" FORCE)
  else()
    set(CMAKE_PREFIX_PATH ${CMAKE_CURRENT_SOURCE_DIR}/lib)
    # Use the headers of the OpenSSL that the Producer SDK built into lib/. Without this, s2n finds the system
    # OpenSSL 3 headers in /usr/include but links the OpenSSL 1.1 lib/libcrypto, and s2n_init() aborts at start.
    set(crypto_INCLUDE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/include CACHE PATH "" FORCE)
  endif()
  add_subdirectory(${cloudwatch_SOURCE_DIR} ${cloudwatch_BINARY_DIR} EXCLUDE_FROM_ALL)
endif()


message(STATUS "KVS C Source dir: ${KinesisVideoProducerC_SOURCE_DIR}")

file(GLOB producerc_HEADERS "${KinesisVideoProducerC_SOURCE_DIR}/src/include")
file(GLOB CANARY_SOURCE_FILES "src/*.cpp")
file(GLOB PIC_HEADERS "${pic_project_SOURCE_DIR}/src/*/include")

include_directories(${cloudwatch_SOURCE_DIR}/src/aws-cpp-sdk-core/include)
include_directories(${cloudwatch_SOURCE_DIR}/generated/src/aws-cpp-sdk-monitoring/include)
include_directories(${cloudwatch_SOURCE_DIR}/generated/src/aws-cpp-sdk-logs/include)

include_directories(${PIC_HEADERS})
include_directories(${producerc_HEADERS})
include_directories(${producercpp_SOURCE_DIR}/src)
include_directories(${producercpp_SOURCE_DIR}/src/credential-providers/)
include_directories(${producercpp_SOURCE_DIR}/open-source/include)
link_directories(${producercpp_SOURCE_DIR}/open-source/lib)
if(USE_AWS_LC)
  # Producer C passes libcurl on by name (-lcurl). Without this directory the canary resolves that name to the
  # system libcurl at link time and binds the AWS SDK's curl calls to its versioned symbols.
  link_directories(${OPEN_SRC_INSTALL_PREFIX}/lib)
endif()


find_package(PkgConfig)
pkg_check_modules(GST_APP REQUIRED gstreamer-app-1.0)
include_directories(${GST_APP_INCLUDE_DIRS})
link_directories(${GST_APP_LIBRARY_DIRS})

set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -std=c++11")
add_executable(producer_cpp_canary
        ${CANARY_SOURCE_FILES})



file(GLOB GST_PLUGIN_SOURCE_FILES "${producercpp_SOURCE_DIR}/src/gstreamer/*.cpp" "${producercpp_SOURCE_DIR}/src/gstreamer/Util/*.cpp")
add_library(gstkvssink MODULE ${GST_PLUGIN_SOURCE_FILES})
target_link_libraries(gstkvssink PRIVATE ${GST_APP_LIBRARIES} KinesisVideoProducer)

target_link_libraries(producer_cpp_canary ${GST_APP_LIBRARIES} KinesisVideoProducer
        aws-cpp-sdk-core
        aws-cpp-sdk-monitoring
        aws-cpp-sdk-logs)
