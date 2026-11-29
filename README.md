# 印扫工作台

适用于 Android 8.0（API 26）及以上的局域网印扫应用。应用直接连接打印机固件，支持直接打印、平板扫描和保存扫描原图。

## 手机和平板使用

1. 安装 APK，把手机和平板连接到可以访问打印机的网络。在「设备」页搜索，或点「手动添加」输入打印机的 IP。启动时会优先检测最近使用的设备。已保存设备可重新检测或移除。
2. 进入「打印」选择文件，上下滑动预览区可连续查看各页。所有纸型使用纵向纸张，横版页面会自动旋转后等比放入。预览上方的「向左旋转」和「向右旋转」每次把当前文件的所有页再转 90°，实际打印采用相同的方向。可在下方选择纸张和颜色、设定分辨率并输入 1–999 份。页码支持 `1,3-5`，留空表示全部。点「启用区域框选」可在当前预览页上拖出矩形，矩形应用到所选的每一页。旋转后可在新方向上重新框选。
3. 点「直接打印」并确认目标设备。应用会从 IPP/IPPS 打印机公布的格式中选择 PDF、PWG Raster、Apple Raster 或 PCLm，并在确认框显示实际格式和输出分辨率。如果打印机只能输出灰度，确认框会明确提示。如果设备只支持单份，应用会把所需份数排进同一任务。设备接收 IPP 任务后，界面会显示设备返回的任务编号（如有）。
4. 在「平板扫描」选择分辨率，把原稿放在扫描玻璃上并盖好，点击「开始扫描」。手动添加也接受完整的 eSCL 地址，例如 `http://192.168.1.50/eSCL`。
5. 扫描后可预览并保存扫描器返回的 JPG 或 PNG 原图。
6. 点击右上角「外观」可切换浅色、深色或跟随系统。

平板窗口宽度达到 600 dp 时，「打印」页自动以双栏显示设置和预览。在右栏可连续滚动和框选。点击预览右上角的「关闭」可清除当前文件。

## 设备连接和管理

- 自动搜索识别 IPP、IPPS、Jetdirect 广播和 eSCL。惠普设备也可通过 LEDM 或 SNMP 识别。设备页的「连接诊断」分别显示可用的打印和扫描服务。不同网段间有可用路由时，可手动输入打印机当前的 IP 地址。
- 「设备」页顶部提供「打印机设置」，在打印和扫描页也可以直接打开。设置页首先展示「维护与诊断」。「高级设置」打开打印机固件管理页，设备通过 IPP 报告的状态和耗材余量显示在设置页下方。
- Epson L3150 可在「维护与诊断」清洁喷头或打印喷嘴检查页。惠普设备公布对应 LEDM 接口时，可以直接执行清洁、打印质量诊断页或校准。由固件网页提供的操作标注「打开设备网页」。部分设备需要在该页输入管理员凭据或设备 PIN。半自动校准需要按提示把校准页放回扫描玻璃。
- Epson L3153 和 L3150 Series 可在「打印机设置 → 废墨垫寿命」查看主废墨垫和无边距打印废墨垫的已用及剩余百分比。进入设置自动读取，也可手动刷新。百分比按打印机的废墨计数上限换算。
- IPPS、eSCL 或设备网页遇到自签名证书时，从「连接诊断」选择「核对打印机证书」。与打印机管理页或已知记录上的 SHA-256 指纹比对后再确认。信任只适用于该地址、端口和证书，更换证书后需重新核对。
- Epson L3150 Series 可使用内置 ESC/P-R 在 A4、Letter 普通纸及 A4、4 × 6 和 5 × 7 英寸光面相纸上打印（360 DPI），也支持爱普生平板扫描协议。提供标准服务的设备优先使用标准协议。

## 文件和设备兼容性

| 输入 | 应用内处理 |
| --- | --- |
| PDF | 分页预览、按页码或框选区域输出，兼容的整页任务保留原 PDF。 |
| 图片 | 读取 Android 图像解码器支持的格式，例如 JPEG、PNG、WebP 和 BMP。多帧图像只打印第一帧。 |
| TXT、Markdown、HTML、CSV、TSV | 本地文本与表格排版，从 HTML 中提取可打印内容。 |
| DOCX | 本地重新排版正文、基本表格及嵌入的常见位图（如 PNG、JPEG）。没有可渲染的正文时会提示。复杂版式或不支持的对象可先导出为 PDF。 |
| XLSX、PPTX | 支持基本文字、表格和单元格。复杂版式、图表、图片、公式和字体的效果可能与 Office 有差异。 |
| 旧版 Office、特殊或加密格式 | 使用对应应用导出 PDF 后选择该 PDF。 |

局域网打印需要设备支持上述格式之一与 IPP `Print-Job`，或是 Epson L3150。IPP 相纸打印取决于打印机公布的纸张尺寸和光面相纸类型。平板扫描需要设备提供支持 JPEG 或 PNG 的 eSCL 平板扫描，或支持 L3150 直连扫描。可用的维护操作由机型与固件决定。

## 构建

使用 JDK 17 或更新版本、Android SDK Platform 36、Google Maven 和 Maven Central。设置 `ANDROID_HOME` 后运行以下命令。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

生成的调试 APK 位于 [app-debug.apk](<app/build/outputs/apk/debug/app-debug.apk>)。调试签名包可用于安装测试，正式分发使用发布密钥签名。

可用 JDK 运行 [StandalonePrintCheck.java](<tools/StandalonePrintCheck.java>)，验证环回 IPP 队列和 LEDM 服务。

```powershell
$src = 'app/src/main/java/com/localprint/studio'
$out = 'app/build/standalone-check'
$classes = @('PrintMedia','RasterPageWriter','RasterOutput','PclmOutput','IppPrinterProbe',
             'IppDirectPrint','LedmDeviceProbe','LedmMaintenance') | ForEach-Object { "$src/$_.java" }
javac -encoding UTF-8 -d $out $classes tools/StandalonePrintCheck.java
java -cp $out com.localprint.studio.StandalonePrintCheck
```

协议参考包括 [IPP 1.1](https://www.rfc-editor.org/rfc/rfc8011)、[PWG Raster](https://ftp.pwg.org/pub/pwg/candidates/cs-ippraster10-20120420-5102.4.pdf)、[CUPS Raster](https://www.cups.org/doc/spec-raster.html)、[PCLm 参考实现](https://github.com/HPInc/jipp/blob/master/jipp-pdl/src/main/kotlin/com/hp/jipp/pdl/pclm/PclmWriter.kt)、[Mopria eSCL](https://mopria.org/specifications)、[HPLIP 固件维护](https://sources.debian.org/src/hplip/3.22.10%2Bdfsg0-2/base/maint.py/) 和 [Epson ESC/P-R 驱动](https://tracker.debian.org/pkg/epson-inkjet-printer-escpr)。
