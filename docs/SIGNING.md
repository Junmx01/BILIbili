# 自己的签名（北飞音乐）

每次安装都用同一个签名，手机上的旧版才能被直接覆盖，数据也会保留。签名文件和密码不放进仓库。

## 第一次：生成签名文件（只做一次）

在 PowerShell 里运行（路径是 Android Studio 自带的 keytool）：

```
& "C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe" -genkeypair -v `
  -keystore "$env:USERPROFILE\.android\biliplay-release.jks" `
  -alias beifei -keyalg RSA -keysize 4096 -validity 36500
```

它会问两次密码，以及名字、地区等信息（随便填即可），最后确认时输入 `y`。

## 告诉 Gradle 签名在哪

打开（没有就新建）`C:\Users\<你的用户名>\.gradle\gradle.properties`，加入下面四行，把密码换成你刚才设置的：

```
BILIPLAY_STORE_FILE=C:/Users/<你的用户名>/.android/biliplay-release.jks
BILIPLAY_STORE_PASSWORD=你的密码
BILIPLAY_KEY_ALIAS=beifei
BILIPLAY_KEY_PASSWORD=你的密码
```

路径要用正斜杠 `/`。

## 备份（一定要做）

- 把 `biliplay-release.jks` 复制到 Google Drive，再复制一份到 U 盘或另一台设备。
- 把密码存进密码管理器。
- 换电脑时，把 `.jks` 文件和上面四行配置一起拷过去，编译出来的包照样能覆盖更新。

签名文件或密码丢了，以后就只能卸载重装，那时只能靠 App 里的“备份数据”找回数据。
