package org.stuvvion.cx

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class CxApplication

fun main(args: Array<String>) {
    runApplication<CxApplication>(*args)
}
