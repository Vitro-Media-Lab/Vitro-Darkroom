# dtandroid engine: libdte (dte.h API) + dte-cli test driver.
# Built as a subdirectory of darktable's src/ (patch 0004 adds DTE_SOURCE_DIR), so it
# inherits darktable's include directories, compile flags and the lib_darktable target.
include_directories(${DARKTABLE_BINDIR} ${CMAKE_SOURCE_DIR}/src ${CMAKE_CURRENT_SOURCE_DIR})

add_library(dte SHARED dte.c dte_ext.c)
target_link_libraries(dte PUBLIC lib_darktable)
set_target_properties(dte PROPERTIES
                      C_VISIBILITY_PRESET default
                      LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/lib/darktable
                      INSTALL_RPATH ${RPATH_ORIGIN})

add_executable(dte-cli dte-cli.c)
target_link_libraries(dte-cli dte)
set_target_properties(dte-cli PROPERTIES
                      RUNTIME_OUTPUT_DIRECTORY ${DARKTABLE_BINDIR}
                      INSTALL_RPATH ${RPATH_ORIGIN}/${REL_BIN_TO_LIBDIR})

install(TARGETS dte DESTINATION ${CMAKE_INSTALL_LIBDIR}/darktable COMPONENT DTApplication)
install(TARGETS dte-cli DESTINATION ${CMAKE_INSTALL_BINDIR} COMPONENT DTApplication)
install(FILES dte.h dte_ext.h DESTINATION ${CMAKE_INSTALL_INCLUDEDIR}/darktable COMPONENT DTApplication)
