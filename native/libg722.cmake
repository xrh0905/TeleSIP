# Upstream forces ThinLTO on Android when the probe succeeds. Raw LLVM bitcode
# embeds the absolute source path even with -ffile-prefix-map. Build regular PIC
# objects, as for the other archives, after upstream has created its target.
cmake_language(DEFER CALL set_property TARGET g722_static
               PROPERTY INTERPROCEDURAL_OPTIMIZATION FALSE)
