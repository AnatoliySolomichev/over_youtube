# Retrofit читает типы ответов suspend-методов из generic-сигнатур. R8 в полном режиме
# вычищает их у того, что не видит в использовании, и запрос падает уже на телефоне
# ("Unable to create call adapter"), хотя отладочная сборка работала.
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*

# Номера строк в трассировках: без них падение в релизе не разобрать.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
