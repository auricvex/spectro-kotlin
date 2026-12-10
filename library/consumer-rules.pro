# Consumer ProGuard rules for the template library.
#
# The library ships no rules of its own: it is pure Kotlin with no
# reflection, so R8 keeps everything reachable from the public API.
# Add a rule here only when the library gains code R8 must keep (for
# example a class instantiated reflectively).
