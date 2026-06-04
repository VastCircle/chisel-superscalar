package superscalar.system

import org.chipsalliance.cde.config.Config
import sifive.blocks.devices.uart.{PeripheryUARTKey, UARTParams}

class WithSuperscalarUART(
  address: BigInt = 0x10000000L,
  baudrate: BigInt = BigInt(115200),
  txEntries: Int = 8,
  rxEntries: Int = 8
) extends Config((site, here, up) => {
  case PeripheryUARTKey =>
    up(PeripheryUARTKey) ++ Seq(
      UARTParams(
        address = address,
        nTxEntries = txEntries,
        nRxEntries = rxEntries,
        initBaudRate = baudrate
      )
    )
})
