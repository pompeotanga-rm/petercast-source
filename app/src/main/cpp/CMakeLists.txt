# PeterCast - modulo nativo AirPlay (UxPlay 1.73.7 + libplist 2.8.1 + OpenSSL libcrypto).
# Android: invocato da Gradle (externalNativeBuild) con -DOPENSSL_ANDROID_DIR=<prefisso>/<ABI>.
# Linux:   cmake -S app/src/main/cpp -B build-host -DPETERCAST_HOST=ON  (harness di test).
cmake_minimum_required(VERSION 3.18)
project(petercast_airplay C)

set(CMAKE_C_STANDARD 11)
set(UX ${CMAKE_CURRENT_SOURCE_DIR}/third_party/uxplay/lib)
set(PL ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libplist)

# ---- OpenSSL (solo libcrypto) ----
if(ANDROID)
  if(NOT OPENSSL_ANDROID_DIR)
    message(FATAL_ERROR "OPENSSL_ANDROID_DIR non impostato (vedi tools/build_openssl_android.sh)")
  endif()
  set(OSSL ${OPENSSL_ANDROID_DIR}/${ANDROID_ABI})
  add_library(ossl_crypto STATIC IMPORTED)
  set_target_properties(ossl_crypto PROPERTIES
    IMPORTED_LOCATION ${OSSL}/lib/libcrypto.a
    INTERFACE_INCLUDE_DIRECTORIES ${OSSL}/include)
  set(CRYPTO_LIB ossl_crypto)
else()
  find_package(OpenSSL REQUIRED)
  set(CRYPTO_LIB OpenSSL::Crypto)
endif()

# ---- libplist ----
file(GLOB PLIST_SRC ${PL}/src/*.c)
add_library(plist_static STATIC ${PLIST_SRC} ${PL}/libcnary/node.c ${PL}/libcnary/node_list.c)
target_include_directories(plist_static PUBLIC ${PL}/include PRIVATE ${PL} ${PL}/src ${PL}/libcnary/include)
target_compile_definitions(plist_static PUBLIC LIBPLIST_STATIC PRIVATE HAVE_CONFIG_H _GNU_SOURCE)
set_target_properties(plist_static PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(plist_static PUBLIC m)

# ---- UxPlay lib ----
file(GLOB UX_SRC ${UX}/*.c ${UX}/playfair/*.c ${UX}/llhttp/*.c)
add_library(uxplay_static STATIC ${UX_SRC} shim/dns_sd_shim.c airplay_core.c)
# lo shim dns_sd.h deve precedere eventuali header di sistema
target_include_directories(uxplay_static BEFORE PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/shim ${CMAKE_CURRENT_SOURCE_DIR}
  ${UX} ${UX}/playfair ${UX}/llhttp)
# libplist 2.8.1 incluso: API >= 2.1 e >= 2.3
target_compile_definitions(uxplay_static PRIVATE _GNU_SOURCE PLIST_210 PLIST_230)
target_link_libraries(uxplay_static PUBLIC plist_static ${CRYPTO_LIB} m)
set_target_properties(uxplay_static PROPERTIES POSITION_INDEPENDENT_CODE ON)
if(NOT MSVC)
  target_compile_options(uxplay_static PRIVATE -Wno-deprecated-declarations -Wno-unused-parameter)
endif()

if(ANDROID)
  add_library(petercast_airplay SHARED airplay_jni.c)
  target_link_libraries(petercast_airplay uxplay_static log)
  # pagine da 16 KB (requisito Android 15+ per le librerie native)
  target_link_options(petercast_airplay PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--gc-sections")
else()
  option(PETERCAST_HOST "harness di test Linux" ON)
  find_package(Threads REQUIRED)
  add_executable(airplay_host host/host_main.c)
  target_link_libraries(airplay_host uxplay_static Threads::Threads)
endif()
