require('dotenv').config();
const { Telegraf } = require('telegraf');
const query = require('./json/quran-list.json');
const cron = require('node-cron');
const moment = require('moment-timezone');
const fs = require('fs')
const { handleChatGPT } = require('./chatGPT');

const BOT_TOKEN = process.env.BOT_TOKEN; // Replace with your Telegram bot token
const CHANNEL_ID = '@NOFap_Power'; // Replace with your channel ID or chat ID
// const CHANNEL_ID = '@nofap_test'; // Replace with your channel ID or chat ID
const CHANNEL_ID_ARRAY = ['@nofap_power'];
let NUMBERS = {
   hadis: 1,
   quran: 0
}

const bot = new Telegraf(BOT_TOKEN);

bot.start((ctx) => {  
    ctx.reply(
      'سلام به ربات ما خوش اومدی', 
      { 
        parse_mode: 'HTML'
      }
    );
  });

const sendMessage = async (prompt) => {
    const messageFromGPT = await handleChatGPT(prompt);
    await bot.telegram.sendMessage(CHANNEL_ID, messageFromGPT, { parse_mode: 'HTML' })
    .then((message) => {
      console.log('Message sent:', message);
    })
    .catch((err) => {
      console.error('Error sending message:', err);
    });
};

function randomNum(min,max) {
  return Math.floor((Math.random())*(max-min+1))+min;
 }

const sendQuranContent = async (prompt) => {
  // Get the current day of the month in Iran's timezone
  const dayOfMonth = moment().tz('Asia/Tehran').date();

  // Access the corresponding object from the query array
  const content = query[NUMBERS.quran]; // Arrays are 0-indexed, days are 1-indexed
  
  if (content) {
    const morningMessage = await handleChatGPT(prompt);

    // Modify the text to include HTML tags
    const textQuery = `<b>${morningMessage}</b>\n
<b><pre>🌱 نشانی آیه: ${content.name} </pre>\n
<span class="tg-spoiler">✨ ترجمه آیات: ${content.description} </span>\n\n
@NOFap_Power</b>`;

  
  for (const CHANNEL_ID of CHANNEL_ID_ARRAY) {
    // Send the video with caption (description)
    bot.telegram.sendVideo(CHANNEL_ID, { source: content.path }, { caption: textQuery, parse_mode: 'HTML' })
      .then((message) => {
        // Increment the quran number
        NUMBERS.quran = NUMBERS.quran === 59 ? 0 : NUMBERS.quran + 1;
        console.log('Video sent:', message.video.file_name);
      })
      .catch((err) => {
        console.error('Error sending video:', err);
      });
    }
  } else {
    console.error('No content found for today.');
  }
};

const sendHadisContent = async (prompt) => {
  // Get the current day of the month in Iran's timezone
  const dayOfMonth = moment().tz('Asia/Tehran').date();

  const hadisText = await handleChatGPT(prompt);

  // Modify the text to include HTML tags
  const textQuery = `<b>${hadisText}\n#امام_مهربانی_ها\n\n
@NOFap_Power</b>`;


for (const CHANNEL_ID of CHANNEL_ID_ARRAY) {
  // Send the video with caption (description)
  bot.telegram.sendPhoto(CHANNEL_ID, { source: `./hadis/${NUMBERS.hadis}.png` }, { caption: textQuery, parse_mode: 'HTML', has_spoiler : true })
    .then((message) => {
      // Increment the hadis number
      NUMBERS.hadis = NUMBERS.hadis === 72 ? 1 : NUMBERS.hadis + 1;
      console.log('Photo sent:', message.message_id);
    })
    .catch((err) => {
      console.error('Error sending video:', err);
    });
  }
};

cron.schedule('00 09 * * *', () => {
    const currentTime = moment().tz('Asia/Tehran').format('HH:mm');
    console.log(`It's ${currentTime} in Iran, sending morning message.`);
    sendQuranContent('Crafting a captivating caption for a cheerful morning greeting with a sprinkle of emojis in native persian language, more than 4 or 5 words, no need translate or use any english word');
  }, {
        scheduled: true,
    timezone: "Asia/Tehran"
});
  
cron.schedule('30 22 * * *', () => {
  const currentTime = moment().tz('Asia/Tehran').format('HH:mm');
  console.log(`It's ${currentTime} in Iran, sending night message.`);

  sendHadisContent(`Write a caption for a good night greeting with no sprinkle of emojis in farsi lan more than 4 or 5 words, no need translate or use any english word`); // Replace with your afternoon message
}, {
  scheduled: true,
  timezone: "Asia/Tehran"
});

bot.launch()
  .then(() => {
    sendMessage('Bot started!');
    console.log('Bot started!');
  })
  .catch((err) => {
    console.error('Bot launch error:', err);
  });