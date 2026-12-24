package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Conversion to sRGB (#108) on every target. lcms2 built the profiles below through
 * `tools/icc_lcms.c` (a v4 Display P3 with the sRGB curve as `para` type 3, a v2 gray profile
 * with a gamma of 2.2, a v2 gray profile with a gamma of 1.8 and a Lab PCS, whose curve lcms2
 * reads as L* (`gray-lab-v2`), and a v4 profile whose `para` type 4 curve lifts black, so black point
 * compensation applies) and converted the samples through each to its built-in sRGB, perceptual,
 * relative and absolute colorimetric. It also built two CMYK printer profiles of lookup tables
 * (`cmyk-tiny-v2`, `mft2` with a Lab PCS, and `cmyk-tiny-v4`, `mAB` with gamma curves), each
 * with its own table for every intent and a paper white, and converted ink through them in
 * every intent. Ours must land within one level.
 */
class ColorConversionTest {

    internal val displayP3 = hex(
        "000002486c636d73043000006d6e74725247422058595a2007ea000a0008000800090035616373704150504c000000000000" +
        "0000000000000000000000000000000000000000f6d6000100000000d32d6c636d7300000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000b646573630000010800000034637072740000" +
        "013c0000004c777470740000018800000014636861640000019c0000002c7258595a000001c8000000146258595a000001dc" +
        "000000146758595a000001f00000001472545243000002040000002067545243000002040000002062545243000002040000" +
        "00206368726d00000224000000246d6c756300000000000000010000000c656e5553000000180000001c0052004700420020" +
        "006200750069006c0074002d0069006e6d6c756300000000000000010000000c656e5553000000300000001c004e006f0020" +
        "0063006f0070007900720069006700680074002c002000750073006500200066007200650065006c007958595a2000000000" +
        "0000f6d6000100000000d32d736633320000000000010c42000005defffff325000007930000fd90fffffba1fffffda20000" +
        "03dc0000c06e58595a2000000000000083df00003dbfffffffbb58595a2000000000000028380000110b0000c8b958595a20" +
        "0000000000004abf0000b13700000ab9706172610000000000030000000266660000f2a700000d59000013d000000a5b6368" +
        "726d00000000000300000000ae14000051ec000043d70000b0a40000266600000f5c" +
        "",
    )

    private val displayP3Samples = hex(
        "edbf88465f03aded29ab14c256e7d85056791a384320c434956872d72c886bcb8fae166602d21cc1fb470c79d939013e6567" +
        "a9042a44082bfe65d723cb622f4a58151b8a4c89113e" +
        "",
    )

    private val displayP3Perceptual = hex(
        "f6bd7f3f60009aef00bb00c900ebd84f567c0c394400c8009d6672ea008a3cce89be006700d600b0fd00007be03f00416567" +
        "ae002b46002cff13da00da5a19465900008d4596003e" +
        "",
    )

    private val displayP3Relative = hex(
        "f6bd7f3f60009aef00bb00c900ebd84f567c0c394400c8009d6672ea008a3cce89be006700d600b0fd00007be03f00416567" +
        "ae002b46002cff13da00da5a19465900008d4596003e" +
        "",
    )

    private val displayP3Absolute = hex(
        "f6bd7f3f60009aef00bb00c900ebd84f567c0c394400c8009d6672ea008a3cce89be006700d600b0fd00007be03f00416567" +
        "ae002b46002cff13da00da5a19465900008d4596003e" +
        "",
    )

    internal val grayGamma22 = hex(
        "000001806c636d73021000006d6e74724752415958595a2007ea000a0008000800090036616373704150504c000000000000" +
        "0000000000000000000000000000000000000000f6d6000100000000d32d6c636d7300000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000464657363000000b400000084637072740000" +
        "013800000021777470740000015c000000146b545243000001700000000e64657363000000000000000e6772617920627569" +
        "6c742d696e00000000000000000e00670072006100790020006200750069006c0074002d0069006e00000000000000000000" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "00000000000000000000000074657874000000004e6f20636f707972696768742c2075736520667265656c79000000005859" +
        "5a20000000000000f6d6000100000000d32d63757276000000000000000102330000" +
        "",
    )

    private val grayGamma22Samples = hex(
        "000b16212c37424d58636e79848f9aa5b0bbc6d1dce7f2fd" +
        "",
    )

    private val grayGamma22Perceptual = hex(
        "0000000303030e0e0e1b1b1b2828283434344040404c4c4c5757576363636e6e6e7a7a7a8585859090909b9b9ba7a7a7b2b2" +
        "b2bcbcbcc7c7c7d2d2d2dddddde8e8e8f2f2f2fdfdfd" +
        "",
    )

    private val grayGamma22Relative = hex(
        "0000000303030e0e0e1b1b1b2828283434344040404c4c4c5757576363636e6e6e7a7a7a8585859090909b9b9ba7a7a7b2b2" +
        "b2bcbcbcc7c7c7d2d2d2dddddde8e8e8f2f2f2fdfdfd" +
        "",
    )

    private val grayGamma22Absolute = hex(
        "0000000303030e0e0e1b1b1b2828283434344040404c4c4c5757576363636e6e6e7a7a7a8585859090909b9b9ba7a7a7b2b2" +
        "b2bcbcbcc7c7c7d2d2d2dddddde8e8e8f2f2f2fdfdfd" +
        "",
    )

    private val grayLab = hex(
        "000001806c636d73021000006d6e7472475241594c61622007ea000b000a0003002c0035616373704150504c000000000000" +
        "0000000000000000000000000000000000000000f6d6000100000000d32d6c636d7300000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000464657363000000b400000084637072740000" +
        "013800000021777470740000015c000000146b545243000001700000000e64657363000000000000000e6772617920627569" +
        "6c742d696e00000000000000000e00670072006100790020006200750069006c0074002d0069006e00000000000000000000" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "00000000000000000000000074657874000000004e6f20636f707972696768742c2075736520667265656c79000000005859" +
        "5a20000000000000f6d6000100000000d32d63757276000000000000000101cc0000" +
        "",
    )

    private val grayLabPerceptual = hex(
        "0000000101010404040909090f0f0f1414141919191f1f1f2525252d2d2d3535353e3e3e4848485353535f5f5f6c6c6c7a7a" +
        "7a8989899a9a9aabababbdbdbdd1d1d1e5e5e5fbfbfb" +
        "",
    )

    private val grayLabRelative = hex(
        "0000000101010404040909090f0f0f1414141919191f1f1f2525252d2d2d3535353e3e3e4848485353535f5f5f6c6c6c7a7a" +
        "7a8989899a9a9aabababbdbdbdd1d1d1e5e5e5fbfbfb" +
        "",
    )

    private val grayLabAbsolute = hex(
        "0000000101010404040909090f0f0f1414141919191f1f1f2525252d2d2d3535353e3e3e4848485353535f5f5f6c6c6c7a7a" +
        "7a8989899a9a9aabababbdbdbdd1d1d1e5e5e5fbfbfb" +
        "",
    )


    private val para4 = hex(
        "000002506c636d73043000006d6e74725247422058595a2007ea000a0008000800090036616373704150504c000000000000" +
        "0000000000000000000000000000000000000000f6d6000100000000d32d6c636d7300000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000b646573630000010800000034637072740000" +
        "013c0000004c777470740000018800000014636861640000019c0000002c7258595a000001c8000000146258595a000001dc" +
        "000000146758595a000001f00000001472545243000002040000002867545243000002040000002862545243000002040000" +
        "00286368726d0000022c000000246d6c756300000000000000010000000c656e5553000000180000001c0052004700420020" +
        "006200750069006c0074002d0069006e6d6c756300000000000000010000000c656e5553000000300000001c004e006f0020" +
        "0063006f0070007900720069006700680074002c002000750073006500200066007200650065006c007958595a2000000000" +
        "0000f6d6000100000000d32d736633320000000000010c42000005defffff325000007930000fd90fffffba1fffffda20000" +
        "03dc0000c06e58595a2000000000000083df00003dbfffffffbb58595a2000000000000028380000110b0000c8b958595a20" +
        "0000000000004abf0000b13700000ab970617261000000000004000000024ccd0000e6660000199a00001eb80000147b0000" +
        "028f000001486368726d00000000000300000000ae14000051ec000043d70000b0a40000266600000f5c" +
        "",
    )

    private val para4Samples = hex(
        "ce795216bb2cb138bbe76bcd6509c2a800dd396d71e38aa62d9d91341c0dc3dbfeb17f21d97631cdbebd479457840f195886" +
        "543d4b06181fe66ac79607b59148f68e462c973c21d7" +
        "",
    )

    private val para4Perceptual = hex(
        "e0815900c51ac83fc8fb70d77e00d0c100ea387c7ff490af00a99c492f0bc4e0ffc18817ec7d30d5c4c338a0609d002a5a93" +
        "5e4a5b002b33f355d09c00c09a00fc8e5a3da75133e4" +
        "",
    )

    private val para4Relative = hex(
        "e1825b00c621c842c8fb71d77f08d1c200ea3c7d80f491b000aa9c4c3316c4e0ffc2891fec7e34d6c5c43ba1619e032f5b94" +
        "604d5d003037f357d09d00c09b00fc8f5c40a75337e5" +
        "",
    )

    private val para4Absolute = hex(
        "e1825b00c621c842c8fb71d77f08d1c200ea3c7d80f491b000aa9c4c3316c4e0ffc2891fec7e34d6c5c43ba1619e032f5b94" +
        "604d5d003037f357d09d00c09b00fc8f5c40a75337e5" +
        "",
    )

    private val cmykSamples = hex(
        "00000000ffffffffff00000000ff00000000ff00000000ff80808080422bc58dc16429996d5c67a26139612bd834a5c76d1c" +
        "e511b0a97967fa6d0b23f739cf5fad78e005b45d74b95b0d75f7fa61374d1e5c45ae810f24a348c917e4cda08df82395c61b" +
        "c6ef5e5e58634ece790fa22696c038e6246e4e11343622beecdaddc0a53352de0af24dd439f52f2bfc6226d2ce3ccfd258e7" +
        "395125c209145ac2521e" +
        "",
    )

    internal val cmykV2 = hex(
        "000007706c636d730210000070727472434d594b4c61622007ea000a0008000900120012616373704150504c000000000000" +
        "0000000000000000000000000000000000000000f6d6000100000000d32d6c636d7300000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000441324230000000b400000236413242310000" +
        "02ec00000236413242320000052400000236777470740000075c000000146d66743200000000040303000001000000000000" +
        "00000000000000000001000000000000000000000000000000010000000200020000ffff0000ffff0000ffff0000fffff9e6" +
        "80017ffaa0be80017ffc140e80007ffff5ed7659ad289e0b79719ead13a37f068394f42d71dad3b09cda7664b8da13757e9a" +
        "8520c093ae685fee79cc9f876a370f2183887d55ba2ca479904e757398c78b140eb7828e80eab74a9fadc4cc737d9585aebc" +
        "0e89822282769ab5d3e649b26012b8ff5b1c0d01850e7c2f9129cc2f7a895996b3c17c490c9684147fc38cb1c869bd8c568d" +
        "b131a9390c6883a8814feab5633776da966c6c7279c912877d727f15e640555ba4549365630898ae121c7c7882aae4474eac" +
        "cc25920d5e7db3bb11ee7c0c8436a6e291a7500d68588bfe5f6d0d9a80fa7c6b9e9380017ffc62b380007ffd0d2f80008000" +
        "9abf768bb7aa601a7993a5d10d017f94818c7074c4f62f1d435eaed9490d0b7982807b455f14b7e25bca3790a5f767660b0f" +
        "81867ed955c8b023a7423140a0b3963f0ae1811a8065e3925284728a9192611a76db11de7c587eb0deda415da01e8e5e5573" +
        "95d211737b5e8245dcc238d9c8858cf24faab14411457af283d199597d2b479d5f267e1359b20cf17fdf7c068fa661a17700" +
        "588f6b5e79e30c867ee67f9b8b195089b02755785fc1a0b70c587e7a81275217bca71bcb2ebda9343bed0ad081667adf2f67" +
        "a7873daa17d299cf535a0a66806c7e740e21800080000b6f800080000a38800080000000ffff0000ffff0000ffff00006d66" +
        "7432000000000403030000010000000000000000000000000000000100000000000000000000000000000001000000020002" +
        "0000ffff0000ffff0000ffff0000ffffff0080017ffaa02780017ffc0a7c80007ffffac67546b22c9d4878b7a2160a0a7eea" +
        "83faf8e97048dcfc9c037552bf2b09d97e7385b2c203b3905c5e76b8a30767cb053f83ec7d09bb35a886921e72189b878c4f" +
        "04cd82d78104b823a332cc70700397e9b3ee049c825f82bc99bbdd3843aa5b5abf54570302fb859e7bc28f93d4a679ed5474" +
        "b9817be0028a84887fbd8ad2d075c463513ab6a9adcd025984108174eed7600575d6952c6a46791808dc7d297efbea19509e" +
        "a85e91f35fd09b6c086a7c1482f6e7ff4931d49b90865ac4b97a08397b9c84aea6af939d4ab964288d535bcf039e81167c05" +
        "9dd880017ffc5e2680007ffd032d8000800099c6757ebdda5b6278dcaa0502fc7f8881b86cc7cca026203cd1b40e42f2015b" +
        "82c77abe5a4bbe1857c43042aa2f64ab00ea81b27eb85068b57cab9f298ba45598b800b9813a8070e73e4d76710b90035dab" +
        "75d708287bf07e8be23a3a67a3b08c9a50b8983f07b67ada8285e00030f1d0948b174a4bb6be07857a62843d98497cda415a" +
        "5a5f7ddd557002ea7fdc7b958df75e417600535c6913793502797ec67f8f89204b43b58150135c2ca45902487e4e81474c7a" +
        "c36410a926dfadc8345c00a7818d7a4e2794abeb364c0e7d9cae4e64003680787e48042e8000800001508000800000058000" +
        "80000000ffff0000ffff0000ffff00006d667432000000000403030000010000000000000000000000000000000100000000" +
        "0000000000000000000000010000000200020000ffff0000ffff0000ffff0000ffffff0080017ff9a02780017ffb0a7c8000" +
        "7ffffac673abb9b39d48779fa7330a0a7ec18493f8e96deceaef9c0373b8c8a509d97e37868cc203bb4c570576b8a8486429" +
        "053f84837c98bb35ae9a94d672189fa98e2704cd8344812bb823a879d7e870039b7fbbb8049c82ba832599bbeb343a9d5b5a" +
        "c8d450dd02fb86767b1f8f93e15879045474c2227b41028a85367fb28ad2dc87cea5513abedbb4ac025984ad81aceed75b38" +
        "7450952c6704780f08dc7cbc7ed4ea194983ae6c91f35afc9f89086a7b7d8367e7ff40f8e14c9086552ec21908397af38561" +
        "a6af968e42bb64288f535661039e813f7b6c9dd880017ffb5e2680007ffd032d8000800099c673eac7215b6277cab05202fc" +
        "7f7681fa6cc7d81e18a53cd1bbdd39c9015b833279f45a4bc76851bb3042b082609100ea81f37e875068bd82b229298ba9c9" +
        "9c6d00b981698081e73e45e26ecd90035884745108287b547e53e23a2ff7a90a8c9a49a19be207b67a1482e6e0002516dcaa" +
        "8b17423dbef40785798b84e098497c6137f45a5f7d8a4f0e02ea7fd67aeb8df759317480535c65a3783002797e977f7f8920" +
        "4359bd88501356cca9cd02487e0d81784c7acd80000026dfb4a6290400a781c979732794b2822b3d0e7da0fb46f40036808a" +
        "7e06042e800080000150800080000005800080000000ffff0000ffff0000ffff000058595a20000000000000ee140000f47b" +
        "0000ca3d" +
        "",
    )

    private val cmykV2Perceptual = hex(
        "f9f9f900000044f8f8f634f5faf9350e0e0e595959717a373a56714d544f9db79a21472da4da46514e693b92d52e923e7999" +
        "412d453b1016113187a05c4d57466f6e22182a060a0acd815546207e32353e8fd375171726d49db3475051151f1d1c2f2d3a" +
        "1737b331ba18333c1e3b258a359ad066e1a65da7" +
        "",
    )

    private val cmykV2Relative = hex(
        "ffffff00000005ffffff06ffffff060e0e0e5657576e79303454714a524c9cb9991d4429a1de374e4b682492dc1b9236769a" +
        "382942381117111e86a25a4a54406d6c201828060b0bd17e4f421b802f323b8ad76f171724d99cb5444d4e151e1c1a2c2b38" +
        "1635b61fc01530391b38228a2c9dd55fe9a858aa" +
        "",
    )

    private val cmykV2Saturation = hex(
        "ffffff00000000ffffff00fffdff000e0e0e5657576c79232d547649524c99ba9515452697e1004e4b6c0094e8009528709b" +
        "262543371017110088a85c4955396e6d21172a060b0bd87a4442158c2f323d7fd960161726df99b6434e4f141e1c182d2b3a" +
        "1338c000cd0e313b16391f911ea8de52f7af51b2" +
        "",
    )

    private val cmykV2Absolute = hex(
        "fdf9fa00000022f9fafc00fafdf9090e0e0e5654556d762f34516e494f4b9bb4961d4228a0d9364e4966298fd81f8f357596" +
        "3729403611161123839f594853416b6a201727060a0bcf7b4e411a7d2f313a8ad26d171623d798b1444b4d151d1b1a2b2a37" +
        "1534b41abc152f381b3721882a9ad35be5a655a7" +
        "",
    )

    internal val cmykV4 = hex(
        "0000086c6c636d730430000070727472434d594b4c61622007ea000a0008000900120012616373704150504c000000000000" +
        "0000000000000000000000000000000000000000f6d6000100000000d32d6c636d7300000000000000000000000000000000" +
        "000000000000000000000000000000000000000000000000000000000000000441324230000000b40000028c413242310000" +
        "03400000028c41324232000005cc0000028c7774707400000858000000146d41422000000000040300000000025c00000000" +
        "000000000000006000000020706172610000000000000000000100007061726100000000000000000001199a706172610000" +
        "0000000000000001333370617261000000000000000000014ccd0303030300000000000000000000000002000000fae08081" +
        "807aa15f8081807c14228080807ff6e376cfadd59ea979eb9f4c13b77f858418f521724cd4849d7776dab99313897f1985a5" +
        "c153af16604e7a46a0266aa10f30840b7dd3bae7a51d90de75e999608b9f0ec58311816bb801a04cc59073f1961aaf6b0e97" +
        "82a482f89b4fd4ba49fc6073b9b85b770d0e85937cab91baccfb7b0359f0b4757cc60ca3849880438d3ec932be4a56e4b1e2" +
        "a9e20c75842c81d1eba0639b775197026cdf7a4312997df07f94e72655b0a4f993f8636b9947122e7cf5832de52b4efaccf1" +
        "92a05edcb46e12007c8884baa7899239505d68c18c8a5fcc0da7817b7ce89f328081807c63168080807d0d3c808080809b5a" +
        "7701b862607a7a0da6770d0e8014820d70e4c5bb2f4c43a1af8849560b8583037bc05f73b89a5c2637c8a69d67ce0b1a8208" +
        "7f58561eb0d3a7e93171a15496d50aec819c80e5e47552d772fc9224617b775211f07cd47f2fdfb9419ea0bf8eec55c89668" +
        "11857bd982c7dd9f3912c94e8d7f4ffab1f511567b6d845599f37da847e55f867e915a0c0cfe805f7c8290356202777758e8" +
        "6bc97a5d0c937f65801a8ba450d9b0d855cd6021a1570c657ef881a85269bd641be72eeca9de3c290adb81e77b5a2f96a82f" +
        "3de817ea9a6953ae0a7080ec7ef30e2f808080800b7a808080800a4280808080000070617261000000000000000000010000" +
        "7061726100000000000000000000fae17061726100000000000000000000f5c36d41422000000000040300000000025c0000" +
        "0000000000000000006000000020706172610000000000000000000100007061726100000000000000000001199a70617261" +
        "00000000000000000001333370617261000000000000000000014ccd0303030300000000000000000000000002000000ffff" +
        "8081807aa0c78081807c0a868080807ffbc175bcb2df9de57930a2b80a147f69847ef9e270b8ddd99c9f75c8bfeb09e37ef1" +
        "8637c2c5b4435cba772fa3aa6833054484707d86bbf0a92e92b0728a9c238cdb04d2835a8185b8dba3d5cd3d70739881b4a2" +
        "04a182e1833e9a55de1643ed5bb6c014575a02fe86247c3e9023d57b7a6754c9ba3b7c5c028c850d803c8b5dd145c527518b" +
        "b75fae7b025b849581f6efc66065764c95c16ab0799108e47da77f7aeb0350efa9069285602f9c0808737c908379e8e7497a" +
        "d57091175b1fba3408417c188532a75694314b04648c8de05c2a03a281977c819e768081807c5e848080807d033080808080" +
        "9a6075f3be985bbd7955aaaf02ff800882396d34cd6c26473d0eb4c24335015c834a7b395aa6bed6581c3072aad9650f00eb" +
        "82337f3750b8b631ac4a29b4a4fa995100b981bb80f1e8264dc4717c90935e08764d08307c6c7f09e31c3aa2a4548d275109" +
        "98d707be7b558308e0e03122d1658ba24a95b774078d7add84c298e17d57419b5aba7e5a55c602ed805c7c108e855e9f7676" +
        "53b0697c79ae027c7f45800f89a94b8eb63750635c88a4fd024a7ecd81c94cc6c42810b92706ae76349100a8820f7ac827bb" +
        "ac9736820e8c9d4a4eb3003680f87ec604328080808001518080808000058080808000007061726100000000000000000001" +
        "00007061726100000000000000000000fae17061726100000000000000000000f5c36d41422000000000040300000000025c" +
        "00000000000000000000006000000020706172610000000000000000000100007061726100000000000000000001199a7061" +
        "726100000000000000000001333370617261000000000000000000014ccd0303030300000000000000000000000002000000" +
        "ffff80818079a0c78081807b0a868080807ffbc1741eba6d9de57817a7da0a147f408517f9e26e5aebda9c9f742cc96e09e3" +
        "7eb58713c2c5bc07575c772fa8f1648d054485077d14bbf0af49956a728aa0488eb504d283c781acb8dba921d8c070739c1a" +
        "bc7404a1833d83a89a55ec1f3ad75bb6c99d512d02fe86fc7b9a9023e23a797d54c9c2e47bbd028c85bc80328b5ddd63cf74" +
        "518bbf9ab560025b8531822eefc65b9474c495c1676b788708e47d397f53eb0349ccaf1a92855b56a02908737bf983ebe8e7" +
        "4139e22d91175583c2db08417b6e85e7a756972542fe648c8fe256b703a281c17be89e768081807b5e848080807d03308080" +
        "80809a60745ec7e85bbd7842b10202ff7ff6827c6d34d8f618be3d0ebc993a03015c83b57a6e5aa6c82f520d3072b13360f2" +
        "00eb82757f0650b8be3fb2dc29b4aa729d0900b981ea8102e82646286f3b909358dd74c508307bcf7ed1e31c3027a9b38d27" +
        "49ea9c7d07be7a8e8369e0e0253bdd878ba2427fbfb3078d7a04856598e17cde382c5aba7e084f5d02ed80567b668e85598a" +
        "74f553b0660878a8027c7f167ffe89a9439dbe4550635723aa77024a7e8b81fa4cc6ce4e00002706b55b292d00a8824b79ec" +
        "27bbb3342b690e8ca19c473a0036810a7e840432808080800151808080800005808080800000706172610000000000000000" +
        "000100007061726100000000000000000000fae17061726100000000000000000000f5c358595a20000000000000ee140000" +
        "f47b0000ca3d" +
        "",
    )

    private val cmykV4Perceptual = hex(
        "fff8f20b02005af7f1fa31eefef82f150f096b696a878d3c4d688062655faec5a82f5631aee248625c7a53a0dd41a84981a1" +
        "413d5348191a104998b2745d655c857b2e1d2d110d09d9895c5724904341479de17e231c29e0a7be5c615d1f221c2a38324a" +
        "1a3fc233c7263e432b47279c3aaddc6be5b363b4" +
        "",
    )

    private val cmykV4Relative = hex(
        "fffef80800003dfef8ff00f8fffe00140d06696768858c344766805f635caec8a929532cabe7385f597a42a0e52fa9417da2" +
        "3838504517180f3b98b6735a6356847a2a1b2b0f0b07de8756521d943f3d4499e6791f1a27e6a7c1585e5b1c1f1a25352f47" +
        "163dc61ece203b412544239d30b2e264eeb65db9" +
        "",
    )

    private val cmykV4Saturation = hex(
        "fffef800000000fffcff00ffffff000b0200676668828d203d65855c625ba9c9a61b5325a0ea005d577f00a1f200ab2f76a3" +
        "213050420f11030899bd7458634c857a28142a040000e5834a500ca23c3b448ce86a1a1326eba4c3565e5a151b141d332d48" +
        "073ed000dd1439411a431ba319bfea56fcbc55c2" +
        "",
    )

    private val cmykV4Absolute = hex(
        "fff8f407000045f8f3ff00f4fff800130c0668646684893347637e5e605aadc3a629512caae2375e5778459ce132a5407c9e" +
        "37374e4317170e3d95b27157615681782a1a2a0f0b07db8455521c913e3c4399e1771f1926e3a3bd585c591c1e1a25332e46" +
        "153bc418ca21393f2542239b2daedf60eab45ab5" +
        "",
    )

    private fun check(name: String, icc: ByteArray, samples: ByteArray, channels: Int, intent: RenderingIntent, want: ByteArray) {
        val n = samples.size / channels
        val bitmap = KiteBitmap(n, 1, IntArray(n) { i ->
            val r = samples[i * channels].toInt() and 0xFF
            val g = if (channels == 3) samples[i * 3 + 1].toInt() and 0xFF else r
            val b = if (channels == 3) samples[i * 3 + 2].toInt() and 0xFF else r
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        })
        val out = ImageKodec.convertToSrgb(bitmap, ColorProfile(icc = icc), intent)
        for (i in 0 until n) for (c in 0 until 3) {
            val got = (out.argb[i] shr (16 - 8 * c)) and 0xFF
            val expected = want[i * 3 + c].toInt() and 0xFF
            assertTrue(abs(got - expected) <= 1, "$name $intent: sample $i channel $c is $got against lcms2's $expected")
        }
    }

    @Test
    fun profilesConvertAsLcms2ConvertsThem() {
        for ((name, icc, samples, results) in listOf(
            Case("Display P3", displayP3, displayP3Samples, listOf(displayP3Perceptual, displayP3Relative, displayP3Absolute)),
            Case("gray 2.2", grayGamma22, grayGamma22Samples, listOf(grayGamma22Perceptual, grayGamma22Relative, grayGamma22Absolute)),
            Case("gray Lab", grayLab, grayGamma22Samples, listOf(grayLabPerceptual, grayLabRelative, grayLabAbsolute)),
            Case("para 4", para4, para4Samples, listOf(para4Perceptual, para4Relative, para4Absolute)),
        )) {
            val channels = if (name.startsWith("gray")) 1 else 3
            val intents = listOf(RenderingIntent.Perceptual, RenderingIntent.RelativeColorimetric, RenderingIntent.AbsoluteColorimetric)
            for ((intent, want) in intents.zip(results)) check(name, icc, samples, channels, intent, want)
        }
    }

    /**
     * A profile with matrix and curves beside tables converts through the intent's own table, else
     * through A2B0, and only then through the matrix (#268), whichever call decodes the file. The
     * colours are lcms2's: the tables give half the light of the matrix.
     */
    @Test
    fun aTableCountsBeforeTheMatrixBesideIt() {
        for (gray in listOf(false, true)) for (version4 in listOf(false, true)) {
            val color = if (gray) 0xFFC8C8C8.toInt() else 0xFFC86432.toInt()
            val matrix = if (gray) 0xFFE5E5E5.toInt() else 0xFFE5A87A.toInt()
            val table = if (gray) 0xFFA8A8A8.toInt() else 0xFFA87A58.toInt()
            for (tables in listOf(emptyList(), listOf("A2B0"), listOf("A2B1"), listOf("A2B2"), listOf("A2B1", "A2B2"))) {
                val icc = IccProfiles.halvingTables(tables, gray, version4)
                val png = ImageKodec.encodePng(KiteBitmap(8, 8, IntArray(64) { color }), PngEncodeOptions(), ImageMetadata(icc = icc))
                for (intent in RenderingIntent.entries) {
                    val own = when (intent) {
                        RenderingIntent.Perceptual -> "A2B0"
                        RenderingIntent.Saturation -> "A2B2"
                        else -> "A2B1"
                    }
                    val want = if (own in tables || "A2B0" in tables) table else matrix
                    val target = ColorTarget.Srgb(intent)
                    val frames = ArrayList<KiteBitmap>()
                    ImageKodec.decodeAnimationFrames(png, colorTarget = target) { frames += it.bitmap }
                    for ((call, bitmap) in listOf(
                        "decode" to ImageKodec.decode(png, colorTarget = target),
                        "decode16" to ImageKodec.decode16(png, colorTarget = target).toBitmap(),
                        "decodePage" to ImageKodec.decodePage(png, 0, colorTarget = target),
                        "decodeReduced" to ImageKodec.decodeReduced(png, 2, colorTarget = target),
                        "decodeScaled" to ImageKodec.decodeScaled(png, 4, 4, colorTarget = target),
                        "decodeDownscaledTo" to ImageKodec.decodeDownscaledTo(png, 3, 3, colorTarget = target),
                        "decodeAnimation" to ImageKodec.decodeAnimation(png, colorTarget = target).frames.single().bitmap,
                        "decodeAnimationDownscaledTo" to ImageKodec.decodeAnimationDownscaledTo(png, 3, 3, colorTarget = target).frames.single().bitmap,
                        "decodeAnimationFrames" to frames.single(),
                    )) {
                        val at = bitmap.argb.indexOfFirst { it != want }
                        assertTrue(at < 0, "$call, tables $tables, gray $gray, v4 $version4, $intent: ${bitmap.argb[maxOf(at, 0)].toUInt().toString(16)} for ${want.toUInt().toString(16)}")
                    }
                }
            }
        }
    }

    @Test
    fun alphaIsKeptAndNothingDeclaredChangesNothing() {
        val bitmap = KiteBitmap(2, 1, intArrayOf(0x40FF0000, 0x80123456.toInt()))
        val out = ImageKodec.convertToSrgb(bitmap, ColorProfile(icc = displayP3))
        assertEquals(0x40, out.argb[0] ushr 24)
        assertEquals(0x80, out.argb[1] ushr 24)
        assertSame(bitmap, ImageKodec.convertToSrgb(bitmap, ColorProfile()))
        assertSame(bitmap, ImageKodec.convertToSrgb(bitmap, ColorProfile(icc = byteArrayOf(1, 2, 3))))
        // A file with no profile decodes the same whatever the target.
        val png = ImageKodec.encodePng(bitmap)
        assertContentEquals(ImageKodec.decode(png).argb, ImageKodec.decode(png, colorTarget = ColorTarget.Srgb()).argb)
    }

    @Test
    fun aDeepStillConvertsAtItsOwnPrecisionInTheAnimationPathToo() {
        // A linear gAMA: a stored 255 of 65535 is sRGB 12, and 0 once cut to its high byte (#113).
        val ramp = PngColorFiles.png(256, 1, 1, 16, IntArray(256) { it }, PngColorFiles.gama(100000))
        val still = ImageKodec.decode(ramp, colorTarget = ColorTarget.Srgb())
        assertEquals(0xFF0C0C0C.toInt(), still[255, 0])
        for (n in listOf(1, Int.MAX_VALUE)) {
            val frame = ImageKodec.decodeAnimation(ramp, maxFrames = n, colorTarget = ColorTarget.Srgb()).frames.single().bitmap
            assertContentEquals(still.argb, frame.argb)
        }
    }

    @Test
    fun cmykProfilesConvertAsLcms2ConvertsThem() {
        val intents = RenderingIntent.entries
        for ((name, icc, results) in listOf(
            Triple("mft2 v2", cmykV2, listOf(cmykV2Perceptual, cmykV2Relative, cmykV2Saturation, cmykV2Absolute)),
            Triple("mAB v4", cmykV4, listOf(cmykV4Perceptual, cmykV4Relative, cmykV4Saturation, cmykV4Absolute)),
        )) {
            for ((intent, want) in intents.zip(results)) {
                val n = cmykSamples.size / 4
                val out = ImageKodec.convertCmykToSrgb(n, 1, cmykSamples, ColorProfile(icc = icc), intent)
                assertNotNull(out, "$name reads as CMYK")
                for (i in 0 until n) for (c in 0 until 3) {
                    val got = (out.argb[i] shr (16 - 8 * c)) and 0xFF
                    val expected = want[i * 3 + c].toInt() and 0xFF
                    assertTrue(abs(got - expected) <= 1, "$name $intent: sample $i channel $c is $got against lcms2's $expected")
                }
            }
        }
        // An RGB profile is no CMYK conversion.
        assertNull(ImageKodec.convertCmykToSrgb(1, 1, ByteArray(4), ColorProfile(icc = displayP3)))
    }

    private data class Case(val name: String, val icc: ByteArray, val samples: ByteArray, val results: List<ByteArray>)

    /** 64 by 64 saturated colours that vary smoothly, at 16 bits: PQ's curve magnifies what 8 bits lose of them. */
    private val saturated = IntArray(64 * 64 * 3) { i ->
        val x = i / 3 % 64
        val y = i / 3 / 64
        when (i % 3) { 0 -> x * 700 + y * 13; 1 -> y * 611 + x * 7; else -> (x + y) * 350 }
    }

    private fun assertFramesConvertAsStills(name: String, file: ByteArray, stills: List<KiteBitmap>) {
        val animation = ImageKodec.decodeAnimation(file, colorTarget = ColorTarget.Srgb())
        assertEquals(stills.size, animation.frames.size, name)
        for ((i, still) in stills.withIndex()) assertContentEquals(still.argb, animation.frames[i].bitmap.argb, "$name: frame $i")
        val turned = ImageKodec.decodeAnimation(file, applyOrientation = true, colorTarget = ColorTarget.Srgb())
        val small = ImageKodec.decodeAnimationDownscaledTo(file, turned.width / 2, turned.height / 2, applyOrientation = true, colorTarget = ColorTarget.Srgb())
        for ((i, frame) in turned.downscaledTo(turned.width / 2, turned.height / 2).frames.withIndex()) {
            assertContentEquals(frame.bitmap.argb, small.frames[i].bitmap.argb, "$name: frame $i at half the size")
        }
        val handed = ArrayList<KiteBitmap>()
        ImageKodec.decodeAnimationFrames(file, colorTarget = ColorTarget.Srgb()) { handed += it.bitmap }
        assertEquals(stills.size, handed.size, name)
        for ((i, still) in stills.withIndex()) assertContentEquals(still.argb, handed[i].argb, "$name: frame $i handed out")
        handed.clear()
        ImageKodec.decodeAnimationFrames(file, turned.width / 2, turned.height / 2, applyOrientation = true, colorTarget = ColorTarget.Srgb()) { handed += it.bitmap }
        assertEquals(stills.size, handed.size, name)
        for ((i, frame) in small.frames.withIndex()) assertContentEquals(frame.bitmap.argb, handed[i].argb, "$name: frame $i handed out at half the size")
    }

    @Test
    fun theFramesOfADeepApngConvertBeforeTheyNarrow() {
        val pq = PngColorFiles.cicp(9, 16)
        fun rgba(w: Int, h: Int, sample: (Int, Int, Int) -> Int): ByteArray {
            val raw = ByteArray(h * (1 + w * 8))
            for (y in 0 until h) for (x in 0 until w) for (k in 0 until 4) {
                val v = sample(x, y, k)
                raw[y * (1 + w * 8) + 1 + x * 8 + k * 2] = (v ushr 8).toByte()
                raw[y * (1 + w * 8) + 2 + x * 8 + k * 2] = v.toByte()
            }
            return Zlib.compress(raw)
        }
        // The second frame lies half clear over a part of the first, blended at 16 bits.
        fun over(x: Int, y: Int, k: Int) = if (k == 3) 30000 else 65535 - saturated[(y * 64 + x) * 3 + k]
        fun control(sequence: Int, w: Int, h: Int, at: Int, blend: Int) = pngChunk(
            "fcTL", beBytes(sequence) + beBytes(w) + beBytes(h) + beBytes(at) + beBytes(at) + byteArrayOf(0, 1, 0, 10, 0, blend.toByte()),
        )
        fun first(x: Int, y: Int, k: Int) = if (k == 3) 65535 else saturated[(y * 64 + x) * 3 + k]
        val apng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            pngChunk("IHDR", beBytes(64) + beBytes(64) + byteArrayOf(16, 6, 0, 0, 0)) + pq + pngChunk("acTL", beBytes(2) + beBytes(0)) +
            control(0, 64, 64, 0, 0) + pngChunk("IDAT", rgba(64, 64, ::first)) +
            control(1, 32, 32, 16, 1) + pngChunk("fdAT", beBytes(2) + rgba(32, 32, ::over)) + pngChunk("IEND", ByteArray(0))
        val second = IntArray(saturated.size) { i ->
            val x = i / 3 % 64 - 16
            val y = i / 3 / 64 - 16
            if (x !in 0 until 32 || y !in 0 until 32) saturated[i]
            else ((over(x, y, i % 3).toLong() * 30000 + saturated[i].toLong() * 35535 + 32767) / 65535).toInt()
        }
        val stills = listOf(saturated, second).map { ImageKodec.decode(PngColorFiles.png(64, 64, 3, 16, it, pq), colorTarget = ColorTarget.Srgb()) }
        assertFramesConvertAsStills("APNG", apng, stills)
    }

    /** A fault ends an animation that converts at 16 bits as it ends any other, and the still that is left converts as [ImageKodec.decode] converts it (#284). */
    @Test
    fun aFaultEndsADeepApngAsItEndsAnyOther() {
        val pq = PngColorFiles.cicp(9, 16)
        val turned = IntArray(saturated.size) { 65535 - saturated[it] }
        fun rows(rgb: IntArray): ByteArray {
            val raw = ByteArray(64 * (1 + 64 * 6))
            for (i in rgb.indices) {
                val at = i / 192 * 385 + 1 + i % 192 * 2
                raw[at] = (rgb[i] ushr 8).toByte()
                raw[at + 1] = rgb[i].toByte()
            }
            return Zlib.compress(raw)
        }
        fun control(sequence: Int, side: Int) =
            pngChunk("fcTL", beBytes(sequence) + beBytes(side) + beBytes(side) + ByteArray(8) + byteArrayOf(0, 1, 0, 10, 0, 0))
        fun spoilt(chunk: ByteArray) = chunk.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        fun file(vararg chunks: ByteArray) = chunks.fold(PNG_SIGNATURE + pngHeader(64, 64, 16, 2) + pq) { all, chunk -> all + chunk } + pngChunk("IEND", ByteArray(0))
        val count = pngChunk("acTL", beBytes(2) + beBytes(0))
        val image = pngChunk("IDAT", rows(saturated))
        val next = pngChunk("fdAT", beBytes(2) + rows(turned))
        val broken = pngChunk("fdAT", beBytes(2) + byteArrayOf(1, 2, 3))
        fun still(rgb: IntArray) = ImageKodec.decode(PngColorFiles.png(64, 64, 3, 16, rgb, pq), colorTarget = ColorTarget.Srgb())
        val first = still(saturated)
        for ((name, data, stills) in listOf(
            Triple("no fault", file(count, control(0, 64), image, control(1, 64), next), listOf(first, still(turned))),
            Triple("a bad checksum", file(count, control(0, 64), image, control(1, 64), spoilt(next)), listOf(first)),
            Triple("a rectangle outside the canvas", file(count, control(0, 64), image, control(1, 65), next), listOf(first)),
            Triple("pixels that do not inflate", file(count, control(0, 64), image, control(1, 64), broken), listOf(first)),
            Triple("no whole frame", file(count, image, control(0, 64), broken, control(1, 64), next), listOf(first)),
            Triple("no frame at all", file(spoilt(count), control(0, 64), image, control(1, 64), next), listOf(first)),
        )) {
            assertFramesConvertAsStills(name, data, stills)
            assertContentEquals(first.argb, ImageKodec.decode(data, colorTarget = ColorTarget.Srgb()).argb, name)
            assertContentEquals(ShortArray(saturated.size) { saturated[it].toShort() }, ImageKodec.decode16(data).samples, name)
        }
    }

    /** An APNG of one frame keeps its frame, delay and play count when it converts, also with a default image of its own. */
    @Test
    fun aDeepApngOfOneFrameConvertsItsFrame() {
        val pq = PngColorFiles.cicp(9, 16)
        val turned = IntArray(saturated.size) { 65535 - saturated[it] }
        fun rows(rgb: IntArray): ByteArray {
            val raw = ByteArray(64 * (1 + 64 * 6))
            for (i in rgb.indices) {
                val at = i / 192 * 385 + 1 + i % 192 * 2
                raw[at] = (rgb[i] ushr 8).toByte()
                raw[at + 1] = rgb[i].toByte()
            }
            return Zlib.compress(raw)
        }
        // A delay of 25/100 s, played three times.
        val control = pngChunk("fcTL", beBytes(0) + beBytes(64) + beBytes(64) + ByteArray(8) + byteArrayOf(0, 25, 0, 100, 0, 0))
        val head = PNG_SIGNATURE + pngHeader(64, 64, 16, 2) + pq + pngChunk("acTL", beBytes(1) + beBytes(3))
        val end = pngChunk("IEND", ByteArray(0))
        fun still(rgb: IntArray) = ImageKodec.decode(PngColorFiles.png(64, 64, 3, 16, rgb, pq), colorTarget = ColorTarget.Srgb())
        for ((name, data) in listOf(
            "the default image is the frame" to head + control + pngChunk("IDAT", rows(turned)) + end,
            "a default image apart" to head + pngChunk("IDAT", rows(saturated)) + control + pngChunk("fdAT", beBytes(1) + rows(turned)) + end,
        )) {
            assertFramesConvertAsStills(name, data, listOf(still(turned)))
            val plain = ImageKodec.decodeAnimation(data)
            val converted = ImageKodec.decodeAnimation(data, colorTarget = ColorTarget.Srgb())
            assertEquals(3, converted.loopCount, name)
            assertEquals(plain.loopCount, converted.loopCount, name)
            assertEquals(250 to 25, converted.frames[0].let { it.delayMillis to it.delayRawCentiseconds }, name)
        }
    }

    @Test
    fun theFramesOfADeepAvifSequenceConvertBeforeTheyNarrow() {
        val wide = KiteBitmap16(64, 64, 3, ShortArray(saturated.size) { saturated[it].toShort() })
        for (depth in listOf(10, 12)) {
            val coded = HeifParts.coded(ImageKodec.encodeAvif16(wide, HeifEncodeOptions(quality = 95, bitDepth = depth, chroma = HeifChroma.Yuv444)))
            val av1C = coded.properties[0].first
            val pq = HeifParts.nclx(9, 16, 9, true)
            val still = HeifBuilder().apply { add(1, "av01", coded.data, listOf(coded.properties[0], HeifParts.ispe(64, 64), pq)) }.build()
            for ((name, box) in listOf("whole" to ByteArray(0), "cut and turned" to HeifParts.clap(40, 30, 4, 5).first + HeifParts.irot(1).first)) {
                val sequence = HeifBuilder("avis", listOf("avis", "msf1", "miaf")).apply {
                    primary = null
                    addTrack(1, "av01", 64, 64, av1C + pq.first + box, listOf(coded.data, coded.data))
                }.build()
                assertEquals(depth, ImageKodec.probe(sequence).bitDepth)
                val want = ImageKodec.decode(still, colorTarget = ColorTarget.Srgb()).let { if (box.isEmpty()) it else it.cropped(16, 22, 40, 30) }
                assertContentEquals(want.argb, ImageKodec.decode(sequence, colorTarget = ColorTarget.Srgb()).argb, "$name at $depth bits")
                assertFramesConvertAsStills("$name at $depth bits", sequence, listOf(want, want))
            }
        }
    }
}
