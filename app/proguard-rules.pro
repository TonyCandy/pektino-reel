# PektinoReel R8 规则
# media3 / okhttp / coil 均自带 consumer rules，此处只需压制与运行时无关的警告。
# 数据类均由 org.json 手工构造（无反射），无需额外 keep。

-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
