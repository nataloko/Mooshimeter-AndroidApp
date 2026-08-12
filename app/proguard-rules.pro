# R8 rules.
#
# The old app referenced a proguard-rules.txt that never existed; it survived only because
# minifyEnabled was false so the task never ran. This file is real and minification is on.
#
# Compose and Kotlin need no rules of their own. Add rules here only when introducing
# reflection or serialized model classes.
#
# Note for later: the old app looked drawables up by name at runtime via
# Resources.getIdentifier ("drawable/bat_icon_" + pct), which resource shrinking cannot see.
# The rewrite draws those on a Canvas instead, so no keep rule is needed.
